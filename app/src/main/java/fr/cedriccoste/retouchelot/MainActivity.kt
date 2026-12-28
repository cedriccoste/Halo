package fr.cedriccoste.retouchelot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.Size
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.io.FileInputStream
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Halo — l'interface (éditeur) est une page web locale (assets/index.html)
 * affichée dans une WebView. Ce fichier fait le lien avec Android :
 *  - liste des photos du téléphone (MediaStore)
 *  - lecture des photos et vignettes pour l'éditeur
 *  - demande d'autorisation de modifier les photos (une seule confirmation pour le lot)
 *  - écriture des photos retouchées (remplacement ou copie) en recopiant date, lieu GPS, etc.
 *  - sauvegarde des originales 30 jours + restauration
 *  - mises à jour automatiques depuis GitHub (cedriccoste/halo, dernière « Release »)
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private val backupDays = 30L

    // transfert rapide des photos retouchées (octets bruts, sans passer par du texte)
    private var binOk = false
    private val renderPool = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pendingBin = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            js("window.onPermissions && window.onPermissions(${hasMediaPermission()})")
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val trashLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            js("window.onTrashResult && window.onTrashResult(${res.resultCode == Activity.RESULT_OK})")
        }

    private val writeLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            js("window.onWriteResult && window.onWriteResult(${res.resultCode == Activity.RESULT_OK})")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread { cleanupBackups() }.start()

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/media/", MediaHandler())
            .build()

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val path = request.url.path ?: ""
                if (path.startsWith("/media/video/")) {
                    val range = request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.value
                    return try { videoResponse(path.removePrefix("/media/video/"), range) } catch (e: Exception) {
                        WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, ByteArrayInputStream(ByteArray(0)))
                    }
                }
                return loader.shouldInterceptRequest(request.url)
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
        ) {
            try {
                WebViewCompat.addWebMessageListener(
                    web, "HaloBin", setOf("https://appassets.androidplatform.net")
                ) { _, message, _, _, reply ->
                    val meta = pendingBin.poll()
                    if (meta == null || message.type != WebMessageCompat.TYPE_ARRAY_BUFFER) {
                        reply.postMessage((meta?.first ?: "") + "|err:transfert")
                    } else {
                        val bytes = message.arrayBuffer
                        // l'écriture se fait hors du fil de l'interface : l'éditeur prépare déjà la photo suivante
                        Thread {
                            val r = try { doSaveBytes(meta.first, bytes, meta.second) }
                                    catch (e: Exception) { "err:" + (e.message ?: e.javaClass.simpleName) }
                            runOnUiThread { try { reply.postMessage(meta.first + "|" + r) } catch (_: Exception) { } }
                        }.start()
                    }
                }
                binOk = true
            } catch (_: Exception) { binOk = false }
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.appBack && window.appBack()) ? 'y' : 'n'") { r ->
                    if (r == null || !r.contains("y")) finish()
                }
            }
        })
    }

    /** Retour dans l'appli (elle était en arrière-plan) : l'éditeur recharge les nouvelles photos. */
    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) js("window.onAppResume && window.onAppResume()")
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    // ---------------------------------------------------------------- autorisations

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun hasMediaPermission(): Boolean = when {
        Build.VERSION.SDK_INT >= 34 ->
            granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> granted(Manifest.permission.READ_MEDIA_IMAGES)
        else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** L'accès aux vidéos est une autorisation distincte de celle des photos (Android 13+). */
    private fun hasVideoPermission(): Boolean = when {
        // uniquement READ_MEDIA_VIDEO : l'accès complet aux photos ne donne pas les vidéos
        Build.VERSION.SDK_INT >= 33 -> granted(Manifest.permission.READ_MEDIA_VIDEO)
        else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun permissionsToRequest(): Array<String> {
        val l = mutableListOf<String>()
        when {
            Build.VERSION.SDK_INT >= 34 -> {
                l += Manifest.permission.READ_MEDIA_IMAGES
                l += Manifest.permission.READ_MEDIA_VIDEO
                l += Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            }
            Build.VERSION.SDK_INT >= 33 -> { l += Manifest.permission.READ_MEDIA_IMAGES; l += Manifest.permission.READ_MEDIA_VIDEO }
            else -> l += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        // indispensable pour lire (et donc recopier) la position GPS des photos
        l += Manifest.permission.ACCESS_MEDIA_LOCATION
        return l.toTypedArray()
    }

    // ---------------------------------------------------------------- MediaStore

    private val collection: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    /** "123" = photo, "v123" = vidéo */
    private fun uriFor(id: String): Uri = VideoService.uriFor(id)

    private fun queryString(uri: Uri, column: String): String? =
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    private fun queryLong(uri: Uri, column: String): Long? =
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }

    /** Flux de l'image d'origine, position GPS comprise (non masquée). */
    private fun openOriginal(uri: Uri): InputStream? {
        if (granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            try {
                return contentResolver.openInputStream(MediaStore.setRequireOriginal(uri))
            } catch (_: Exception) { }
        }
        return contentResolver.openInputStream(uri)
    }

    private fun listPhotosJson(offset: Int, limit: Int): String {
        val out = JSONArray()
        val proj = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
        )
        val args = Bundle().apply {
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        contentResolver.query(collection, proj, args, null)?.use { c ->
            while (c.moveToNext()) {
                val taken = if (c.isNull(2)) 0L else c.getLong(2)
                val added = if (c.isNull(3)) 0L else c.getLong(3) * 1000L
                out.put(JSONObject().apply {
                    put("id", c.getLong(0).toString())
                    put("name", c.getString(1) ?: "photo.jpg")
                    put("date", if (taken > 0) taken else added)
                })
            }
        }
        return out.toString()
    }

    // ---------------------------------------------------------------- galerie : photos et vidéos mélangées

    private fun listMediaJson(offset: Int, limit: Int): String {
        val out = JSONArray()
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DURATION,
        )
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" +
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")"
            )
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        contentResolver.query(files, proj, args, null)?.use { c ->
            while (c.moveToNext()) {
                val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val taken = if (c.isNull(3)) 0L else c.getLong(3)
                val added = if (c.isNull(4)) 0L else c.getLong(4) * 1000L
                out.put(JSONObject().apply {
                    put("id", (if (video) "v" else "") + c.getLong(0))
                    put("kind", if (video) "video" else "photo")
                    put("name", c.getString(2) ?: "")
                    put("date", if (taken > 0) taken else added)
                    put("duration", if (c.isNull(5)) 0L else c.getLong(5))
                })
            }
        }
        return out.toString()
    }

    /** La WebView ne lit pas le HEIC : on lui sert la photo convertie à la volée (le fichier n'est pas modifié). */
    private fun heicAsJpeg(src: ImageDecoder.Source, maxSide: Int, quality: Int): ByteArray {
        val bmp = HeicIo.decode(src, maxSide)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    /** Photo à la taille de l'écran (décodage réduit, redressée) pour la visionneuse : rapide même à 50 Mpx. */
    private fun viewJpeg(uri: Uri): ByteArray? {
        if (HeicIo.isHeic(contentResolver.openInputStream(uri))) return heicAsJpeg(ImageDecoder.createSource(contentResolver, uri), 2400, 90)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 2400) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        val orientation = try {
            contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } ?: 1
        } catch (e: Exception) { 1 }
        PhotoEngine.matrixFor(orientation)?.let { m ->
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r !== bmp) { bmp.recycle(); bmp = r }
        }
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    private fun mediaInfoJson(id: String): String {
        val uri = uriFor(id)
        val j = JSONObject()
        val proj = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DURATION,
        )
        contentResolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                j.put("name", c.getString(0) ?: "")
                j.put("size", if (c.isNull(1)) 0L else c.getLong(1))
                j.put("width", if (c.isNull(2)) 0 else c.getInt(2))
                j.put("height", if (c.isNull(3)) 0 else c.getInt(3))
                j.put("folder", c.getString(4) ?: "")
                val taken = if (c.isNull(5)) 0L else c.getLong(5)
                j.put("date", if (taken > 0) taken else (if (c.isNull(6)) 0L else c.getLong(6) * 1000L))
                j.put("duration", if (c.isNull(7)) 0L else c.getLong(7))
            }
        }
        try {
            if (id.startsWith("v")) {
                val r = android.media.MediaMetadataRetriever()
                try {
                    r.setDataSource(this, uri)
                    val loc = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION)
                    val m = Regex("([+-]\\d+\\.?\\d*)([+-]\\d+\\.?\\d*)").find(loc ?: "")
                    if (m != null) { j.put("lat", m.groupValues[1].toDouble()); j.put("lon", m.groupValues[2].toDouble()) }
                } finally { r.release() }
            } else {
                openOriginal(uri)?.use { s -> ExifInterface(s).latLong?.let { j.put("lat", it[0]); j.put("lon", it[1]) } }
            }
        } catch (e: Exception) { }
        return j.toString()
    }

    // ---------------------------------------------------------------- vidéos

    private fun listVideosJson(offset: Int, limit: Int): String {
        val out = JSONArray()
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DURATION,
        )
        val args = Bundle().apply {
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Video.Media.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, args, null)?.use { c ->
            while (c.moveToNext()) {
                val taken = if (c.isNull(2)) 0L else c.getLong(2)
                val added = if (c.isNull(3)) 0L else c.getLong(3) * 1000L
                out.put(JSONObject().apply {
                    put("id", "v" + c.getLong(0))
                    put("name", c.getString(1) ?: "video.mp4")
                    put("date", if (taken > 0) taken else added)
                    put("duration", if (c.isNull(4)) 0L else c.getLong(4))
                })
            }
        }
        return out.toString()
    }

    /** /media/video/{full|orig}/{id} — sert la vidéo au lecteur de l'éditeur, avec avance/retour (Range). */
    @Suppress("UNUSED_PARAMETER")
    private fun videoResponse(rest: String, range: String?): WebResourceResponse {
        val parts = rest.split('/')
        val kind = parts[0]
        val id = parts[1]
        val backup = if (kind == "orig") findBackup(id) else null
        val uri = uriFor(id)
        val stream: InputStream =
            if (backup != null) FileInputStream(backup)
            else (contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IllegalStateException("introuvable")).createInputStream()
        // Important : on renvoie le fichier ENTIER, sans rien sauter. Quand le lecteur demande un morceau
        // (en-tête « Range »), c'est la WebView elle-même qui avance dans ce flux et fabrique la réponse
        // partielle. Sauter les octets ici en plus les faisait sauter deux fois : les vidéos dont l'index
        // est en fin de fichier (celles des téléphones) restaient bloquées sur le chargement.
        val mime = (if (backup == null) contentResolver.getType(uri) else null) ?: "video/mp4"
        // pas d'en-têtes de taille ici non plus : la WebView les calcule elle-même à partir du flux
        return WebResourceResponse(mime, null, stream)
    }

    private fun startVideoJobs(json: String): String {
        val arr = JSONArray(json)
        if (!VideoService.running) VideoService.jobs.clear()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            VideoService.jobs.add(VideoService.Job(o.getString("id"), o.optString("mode", "replace"), o.getJSONObject("e")))
        }
        runOnUiThread {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            ContextCompat.startForegroundService(this, Intent(this, VideoService::class.java))
        }
        return "ok"
    }

    // ---------------------------------------------------------------- sauvegardes des originales

    private val backupDir: File get() = File(filesDir, "originales").apply { mkdirs() }

    private fun findBackup(id: String): File? =
        backupDir.listFiles()?.firstOrNull { it.name.startsWith("${id}__") }

    /** Copie l'originale (avec GPS) avant la première modification. */
    private fun ensureBackup(id: String, uri: Uri, name: String): File {
        findBackup(id)?.let { return it }
        val f = File(backupDir, "${id}__" + name.replace('/', '_'))
        val input = openOriginal(uri) ?: throw IllegalStateException("lecture impossible")
        input.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        return f
    }

    private fun cleanupBackups() {
        val limit = System.currentTimeMillis() - backupDays * 24L * 3600L * 1000L
        backupDir.listFiles()?.forEach { if (it.lastModified() < limit) it.delete() }
    }

    // ---------------------------------------------------------------- EXIF

    private val exifTags = arrayOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD, ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_SPEED_REF,
    )

    /** Recopie date, lieu, appareil… de l'originale vers la photo retouchée. */
    private fun copyExif(from: File, to: File) {
        try {
            val src = ExifInterface(from.absolutePath)
            val dst = ExifInterface(to.absolutePath)
            // second lecteur (celui d'Android) : il comprend certains fichiers que le premier lit à moitié (lieu manquant)
            val alt = try { android.media.ExifInterface(from.absolutePath) } catch (_: Exception) { null }
            for (tag in exifTags) (src.getAttribute(tag) ?: alt?.getAttribute(tag))?.let { dst.setAttribute(tag, it) }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Halo")
            dst.saveAttributes()
        } catch (_: Exception) {
            // si l'EXIF échoue, la photo est quand même enregistrée
        }
    }

    // ---------------------------------------------------------------- enregistrement

    /** @return "ok" (remplacée), "ok:copy" (copie créée) ; lève une exception en cas d'échec */
    private fun doSave(id: String, b64: String, mode: String): String =
        doSaveBytes(id, Base64.decode(b64, Base64.DEFAULT), mode)

    private fun doSaveBytes(id: String, bytes: ByteArray, mode: String): String =
        saveWith(id, mode) { _ ->
            Rendered({ it.writeBytes(bytes) }, { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalStateException("image illisible") })
        }

    /** Une photo calculée, qu'on peut écrire en JPEG ou récupérer en image pour l'encoder en HEIC. */
    private class Rendered(val writeJpeg: (File) -> Unit, val bitmap: () -> Bitmap)

    /** Pourquoi la dernière photo HEIC n'a pas pu être réécrite dans son format (affiché par l'éditeur). */
    @Volatile private var heicError = ""

    private fun hasPlace(f: File): Boolean = try {
        ExifInterface(f.absolutePath).latLong != null || android.media.ExifInterface(f.absolutePath).getLatLong(FloatArray(2))
    } catch (_: Exception) { false }

    /** Réécrit la photo HEIC dans son format, avec date, lieu et appareil. Contrôlé avant de remplacer l'originale. */
    private fun encodeHeic(bmp: Bitmap, original: File, id: String): File {
        val out = File(cacheDir, "out_$id.heic")
        val carrier = File(cacheDir, "exif_$id.jpg")
        try {
            val dot = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            PhotoEngine.writeJpeg(dot, carrier)
            dot.recycle()
            copyExif(original, carrier)
            // le bloc EXIF est préparé dans un minuscule JPEG : on y inscrit les vraies dimensions de la photo
            ExifInterface(carrier.absolutePath).apply {
                val w = (bmp.width and 1.inv()).toString()
                val h = (bmp.height and 1.inv()).toString()
                setAttribute(ExifInterface.TAG_IMAGE_WIDTH, w)
                setAttribute(ExifInterface.TAG_IMAGE_LENGTH, h)
                setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w)
                setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h)
                saveAttributes()
            }
            HeicIo.encode(bmp, HeicIo.exifBlock(carrier), hasPlace(original), out)
            return out
        } catch (e: Throwable) {
            out.delete()
            throw e
        } finally {
            carrier.delete()
        }
    }

    /** Taille de la photo telle que le moteur natif la calculera (redressée, limitée à 8192 px). "0,0" = pas prise en charge. */
    private fun plannedSize(id: String): String {
        val uri = uriFor(id)
        val mime = contentResolver.getType(uri)
        if (mime != "image/jpeg" && !HeicIo.isHeicMime(mime)) return "0,0"
        val bk = findBackup(id)
        if (HeicIo.isHeic(bk?.inputStream() ?: contentResolver.openInputStream(uri))) {
            val sz = HeicIo.size(if (bk != null) ImageDecoder.createSource(bk) else ImageDecoder.createSource(contentResolver, uri))
            val (w, h) = HeicIo.fit(sz.width, sz.height, PhotoEngine.MAX_SIDE)
            return "$w,$h"
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val orientation: Int
        val backup = findBackup(id)
        if (backup != null) {
            BitmapFactory.decodeFile(backup.absolutePath, o)
            orientation = ExifInterface(backup.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        } else {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            orientation = contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } ?: 1
        }
        if (o.outWidth <= 0 || o.outHeight <= 0) return "0,0"
        val (w, h) = PhotoEngine.plannedSize(o.outWidth, o.outHeight, orientation)
        return "$w,$h"
    }

    /**
     * Enregistre une photo retouchée : `produce` la calcule à partir de l'originale sauvegardée,
     * puis on recopie date/lieu et on remplace (dans le même format) ou on crée une copie JPEG.
     */
    private fun saveWith(id: String, mode: String, produce: (File) -> Rendered): String {
        val uri = uriFor(id)
        val name = queryString(uri, MediaStore.Images.Media.DISPLAY_NAME) ?: "photo_$id.jpg"
        val mime = queryString(uri, MediaStore.Images.Media.MIME_TYPE) ?: "image/jpeg"
        val original = ensureBackup(id, uri, name)
        val rendered = produce(original)
        heicError = ""

        if (mode == "replace" && HeicIo.isHeicMime(mime)) {
            val heic = try { encodeHeic(rendered.bitmap(), original, id) } catch (e: Throwable) {
                heicError = (e.message ?: e.javaClass.simpleName).replace(Regex("[|,=]"), " ").take(120)
                null
            }
            if (heic != null) try {
                contentResolver.openOutputStream(uri, "wt")?.use { o -> heic.inputStream().use { it.copyTo(o) } }
                    ?: throw IllegalStateException("écriture impossible")
                return "ok"
            } finally { heic.delete() }
            // encodage HEIC refusé par le téléphone : l'originale reste intacte, on enregistre une copie JPEG
        }

        val tmp = File(cacheDir, "out_$id.jpg")
        // un PNG ou un HEIC ne peut pas recevoir un JPEG : on crée une copie à la place
        val replace = mode == "replace" && (mime == "image/jpeg" || mime == "image/jpg")
        try {
            rendered.writeJpeg(tmp)
            copyExif(original, tmp)
            if (replace) {
                contentResolver.openOutputStream(uri, "wt")?.use { o -> tmp.inputStream().use { it.copyTo(o) } }
                    ?: throw IllegalStateException("écriture impossible")
                return "ok"
            }
            val jpgName = name.substringBeforeLast('.') + ".jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, jpgName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Retouches")
                put(MediaStore.Images.Media.IS_PENDING, 1)
                queryLong(uri, MediaStore.Images.Media.DATE_TAKEN)?.let { put(MediaStore.Images.Media.DATE_TAKEN, it) }
            }
            val dest = contentResolver.insert(collection, values) ?: throw IllegalStateException("création impossible")
            contentResolver.openOutputStream(dest)?.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(dest, values, null, null)
            return "ok:copy"
        } finally {
            tmp.delete()
        }
    }

    private fun doRestore(id: String): String {
        val f = findBackup(id) ?: return "err:aucune sauvegarde"
        val uri = uriFor(id)
        contentResolver.openOutputStream(uri, "wt")?.use { o -> f.inputStream().use { it.copyTo(o) } }
            ?: return "err:écriture impossible"
        return "ok"
    }

    // ---------------------------------------------------------------- mises à jour (GitHub Releases)

    private val releaseApi = "https://api.github.com/repos/cedriccoste/halo/releases/latest"
    @Volatile private var pendingUpdateUrl: String? = null

    @Suppress("DEPRECATION")
    private fun localVersionCode(): Long = packageManager.getPackageInfo(packageName, 0).longVersionCode

    @Suppress("DEPRECATION")
    private fun localVersionName(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"

    /** Cherche une version plus récente ; répond à window.onUpdateInfo(info | false | null). */
    private fun checkUpdate() {
        Thread {
            try {
                val c = (URL(releaseApi).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Accept", "application/vnd.github+json")
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                if (c.responseCode != 200) {
                    js("window.onUpdateInfo && window.onUpdateInfo(null)")
                    return@Thread
                }
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val tag = j.optString("tag_name")                       // ex. v1.12
                val remoteCode = tag.substringAfterLast('.').toLongOrNull() ?: 0L
                var url: String? = null
                val assets = j.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
                    }
                }
                if (remoteCode > localVersionCode() && url != null) {
                    pendingUpdateUrl = url
                    val info = JSONObject()
                        .put("version", tag.removePrefix("v"))
                        .put("notes", j.optString("body").take(600))
                    js("window.onUpdateInfo && window.onUpdateInfo($info)")
                } else {
                    js("window.onUpdateInfo && window.onUpdateInfo(false)")
                }
            } catch (e: Exception) {
                js("window.onUpdateInfo && window.onUpdateInfo(null)")
            }
        }.start()
    }

    /** Télécharge l'APK puis ouvre l'installeur Android. Progression : window.onUpdateProgress(0..1 | -1 erreur | -2 autorisation). */
    private fun installUpdate() {
        val url = pendingUpdateUrl ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            js("window.onUpdateProgress && window.onUpdateProgress(-2)")
            return
        }
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val f = File(dir, "halo.apk")
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                val total = c.contentLengthLong
                c.inputStream.use { input ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0 && done - last > total / 40) {
                                last = done
                                js("window.onUpdateProgress && window.onUpdateProgress(${done.toDouble() / total})")
                            }
                        }
                    }
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                js("window.onUpdateProgress && window.onUpdateProgress(1)")
                runOnUiThread { startActivity(intent) }
            } catch (e: Exception) {
                js("window.onUpdateProgress && window.onUpdateProgress(-1)")
            }
        }.start()
    }

    // ---------------------------------------------------------------- fichiers servis à l'éditeur

    /** /media/thumb/{id}  /media/full/{id}  /media/orig/{id} (sauvegarde si elle existe) */
    private inner class MediaHandler : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            return try {
                val parts = path.substringBefore('?').split('/')
                if (parts.size < 2) return notFound()
                val kind = parts[0]
                val id = parts[1]
                val uri = uriFor(id)
                when (kind) {
                    "thumb" -> {
                        val bmp = contentResolver.loadThumbnail(uri, Size(480, 480), null)
                        val bos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos)
                        bmp.recycle()
                        WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bos.toByteArray()))
                    }
                    "poster" -> {
                        // image d'aperçu d'une vidéo, assez grande pour la visionneuse
                        val bmp = contentResolver.loadThumbnail(uri, Size(1600, 1600), null)
                        val bos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos)
                        bmp.recycle()
                        WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bos.toByteArray()))
                    }
                    "view" -> {
                        val bytes = viewJpeg(uri) ?: return notFound()
                        WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bytes))
                    }
                    // full/orig : pleine résolution ; prev/prevorig : aperçu de l'éditeur (réduit seulement pour le HEIC)
                    "orig", "full", "prev", "prevorig" -> {
                        val b = if (kind == "orig" || kind == "prevorig") findBackup(id) else null
                        val small = kind.startsWith("prev")
                        if (HeicIo.isHeic(b?.inputStream() ?: contentResolver.openInputStream(uri))) {
                            val src = if (b != null) ImageDecoder.createSource(b) else ImageDecoder.createSource(contentResolver, uri)
                            val jpeg = heicAsJpeg(src, if (small) 2400 else PhotoEngine.MAX_SIDE, if (small) 92 else 97)
                            WebResourceResponse("image/jpeg", null, ByteArrayInputStream(jpeg))
                        } else if (b != null) WebResourceResponse("image/jpeg", null, b.inputStream())
                        else WebResourceResponse(contentResolver.getType(uri) ?: "image/jpeg", null, contentResolver.openInputStream(uri))
                    }
                    else -> notFound()
                }
            } catch (e: Exception) {
                notFound()
            }
        }

        private fun notFound() =
            WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, ByteArrayInputStream(ByteArray(0)))
    }

    // ---------------------------------------------------------------- pont JavaScript

    private inner class Bridge {
        @JavascriptInterface
        fun hasPermission(): Boolean = hasMediaPermission()

        /** Vrai si l'utilisateur a activé « Gestion des médias » pour Halo : plus de confirmation Android à chaque lot. */
        @JavascriptInterface
        fun canManageMedia(): Boolean = Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(this@MainActivity)

        @JavascriptInterface
        fun openManageMedia() = runOnUiThread {
            try {
                if (Build.VERSION.SDK_INT >= 31)
                    startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }

        @JavascriptInterface
        fun hasVideoPermission(): Boolean = this@MainActivity.hasVideoPermission()

        @JavascriptInterface
        fun openSettings() = runOnUiThread {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        @JavascriptInterface
        fun requestPermission() = runOnUiThread { permLauncher.launch(permissionsToRequest()) }

        @JavascriptInterface
        fun listPhotos(offset: Int, limit: Int): String =
            try { listPhotosJson(offset, limit) } catch (e: Exception) { "[]" }

        /** Une seule boîte de dialogue Android pour autoriser la modification de tout le lot. */
        @JavascriptInterface
        fun requestWrite(idsJson: String) {
            val arr = JSONArray(idsJson)
            val uris = (0 until arr.length()).map { uriFor(arr.getString(it)) }
            runOnUiThread {
                try {
                    val pi = MediaStore.createWriteRequest(contentResolver, uris)
                    writeLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                } catch (e: Exception) {
                    js("window.onWriteResult && window.onWriteResult(false)")
                }
            }
        }

        @JavascriptInterface
        fun saveImage(id: String, b64: String, mode: String): String =
            try { doSave(id, b64, mode) } catch (e: Exception) { "err:" + (e.message ?: e.javaClass.simpleName) }

        @JavascriptInterface
        fun imageSize(id: String): String = try { plannedSize(id) } catch (e: Exception) { "0,0" }

        /** Calcul natif d'une photo en pleine résolution ; réponse par window.onNativeSave(id, résultat). */
        @JavascriptInterface
        fun renderSave(json: String): String {
            val job = JSONObject(json)
            val id = job.getString("id")
            val mode = job.optString("mode", "replace")
            renderPool.execute {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val r = try {
                    var tm = ""
                    var t1 = 0L
                    var bmp: Bitmap? = null
                    val res = try {
                        saveWith(id, mode) { original ->
                            val (b, t) = PhotoEngine.render(original, job)
                            tm = t
                            bmp = b
                            t1 = android.os.SystemClock.elapsedRealtime()
                            Rendered({ PhotoEngine.writeJpeg(b, it) }, { b })
                        }
                    } finally { bmp?.recycle() }
                    val t2 = android.os.SystemClock.elapsedRealtime()
                    "$res|$tm,enc=${t2 - t1},all=${t2 - t0}" + (if (heicError.isNotEmpty()) ",err=$heicError" else "")
                } catch (e: Throwable) {
                    "err:" + (e.message ?: e.javaClass.simpleName)
                }
                js("window.onNativeSave && window.onNativeSave(${JSONObject.quote(id)}, ${JSONObject.quote(r)})")
            }
            return "ok"
        }

        @JavascriptInterface
        fun binSupported(): Boolean = binOk

        /** Annonce la photo dont les octets vont arriver par HaloBin.postMessage. */
        @JavascriptInterface
        fun beginSave(id: String, mode: String) { pendingBin.add(Pair(id, mode)) }

        @JavascriptInterface
        fun resetBin() { pendingBin.clear() }

        @JavascriptInterface
        fun listBackups(): String {
            val out = JSONArray()
            backupDir.listFiles()?.forEach { f ->
                val id = f.name.substringBefore("__")
                out.put(JSONObject().apply {
                    put("id", id)
                    put("name", f.name.substringAfter("__"))
                    put("date", f.lastModified())
                })
            }
            return out.toString()
        }

        @JavascriptInterface
        fun restoreBackup(id: String): String =
            try { doRestore(id) } catch (e: Exception) { "err:" + (e.message ?: e.javaClass.simpleName) }

        @JavascriptInterface
        fun listMedia(offset: Int, limit: Int): String =
            try { listMediaJson(offset, limit) } catch (e: Exception) {
                JSONObject().put("error", e.javaClass.simpleName + " : " + (e.message ?: "")).toString()
            }

        /** Lecture d'une vidéo dans le lecteur plein écran de Halo (tous les formats que le téléphone sait lire). */
        @JavascriptInterface
        fun playVideo(id: String) = runOnUiThread {
            try { startActivity(Intent(this@MainActivity, PlayerActivity::class.java).setData(uriFor(id))) } catch (e: Exception) { }
        }

        @JavascriptInterface
        fun mediaInfo(id: String): String = try { mediaInfoJson(id) } catch (e: Exception) { "{}" }

        @JavascriptInterface
        fun share(id: String) = runOnUiThread {
            try {
                val uri = uriFor(id)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = contentResolver.getType(uri) ?: "*/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, null))
            } catch (e: Exception) { }
        }

        @JavascriptInterface
        fun openMap(lat: Double, lon: Double) = runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?q=$lat,$lon"))) } catch (e: Exception) { }
        }

        /** Met des photos / vidéos à la corbeille d'Android (récupérables 30 jours) ; réponse par window.onTrashResult. */
        @JavascriptInterface
        fun trash(idsJson: String) {
            val arr = JSONArray(idsJson)
            val uris = (0 until arr.length()).map { uriFor(arr.getString(it)) }
            runOnUiThread {
                try {
                    val pi = MediaStore.createTrashRequest(contentResolver, uris, true)
                    trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                } catch (e: Exception) {
                    js("window.onTrashResult && window.onTrashResult(false)")
                }
            }
        }

        @JavascriptInterface
        fun listVideos(offset: Int, limit: Int): String =
            try { listVideosJson(offset, limit) } catch (e: Exception) {
                JSONObject().put("error", e.javaClass.simpleName + " : " + (e.message ?: "")).toString()
            }

        @JavascriptInterface
        fun startVideoJobs(json: String): String =
            try { this@MainActivity.startVideoJobs(json) } catch (e: Exception) { "err:" + (e.message ?: e.javaClass.simpleName) }

        @JavascriptInterface
        fun videoStatus(): String = VideoService.statusJson()

        @JavascriptInterface
        fun getVersion(): String = localVersionName()

        @JavascriptInterface
        fun checkUpdate() = this@MainActivity.checkUpdate()

        @JavascriptInterface
        fun installUpdate() = this@MainActivity.installUpdate()
    }
}
