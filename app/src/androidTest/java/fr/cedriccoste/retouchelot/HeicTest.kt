package fr.cedriccoste.retouchelot

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebView
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Parcours complet sur une photo HEIC façon iPhone : ouvrir, retoucher, remplacer, contrôler, rétablir. */
@RunWith(AndroidJUnit4::class)
class HeicTest {

    @get:Rule
    val perms: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION
    )

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun log(s: String) { Log.i("HALOTEST", s) }

    private fun insert(bytes: ByteArray, name: String): Uri {
        val r = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/heic")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val u = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
        r.openOutputStream(u)!!.use { it.write(bytes) }
        v.clear(); v.put(MediaStore.Images.Media.IS_PENDING, 0)
        r.update(u, v, null, null)
        return u
    }

    private fun content(u: Uri): ByteArray = ctx.contentResolver.openInputStream(MediaStore.setRequireOriginal(u))!!.use { it.readBytes() }

    private lateinit var web: WebView
    private fun js(code: String): String {
        val l = CountDownLatch(1)
        var out = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync { web.evaluateJavascript(code) { out = it ?: "null"; l.countDown() } }
        assertTrue("js bloqué : $code", l.await(30, TimeUnit.SECONDS))
        return out
    }

    /** Exécute du code asynchrone de l'éditeur et attend son résultat. */
    private fun run(body: String): String {
        js("window.__r = undefined; (async () => { try { window.__r = String(await (async () => { $body })()); } catch (e) { window.__r = 'EXC ' + (e.stack || e); } })(); 0")
        for (i in 0 until 240) {
            val r = js("window.__r")
            if (r != "null") return r.trim('"')
            Thread.sleep(500)
        }
        return "DELAI"
    }

    /** Couleur au centre des quatre quarts de l'image. */
    private fun corners(f: File): List<Int> {
        val b = HeicIo.decode(ImageDecoder.createSource(f), 1024)
        val dx = 10
        return listOf(b.getPixel(b.width / 4 + dx, b.height / 4 + dx), b.getPixel(b.width * 3 / 4 + dx, b.height / 4 + dx),
            b.getPixel(b.width / 4 + dx, b.height * 3 / 4 + dx), b.getPixel(b.width * 3 / 4 + dx, b.height * 3 / 4 + dx))
    }
    private fun hex(l: List<Int>) = l.joinToString(" ") { String.format("%06x", it and 0xffffff) }
    private fun luma(c: Int) = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10

    @Test
    fun parcoursHeic() {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("iphone.heic").use { it.readBytes() }
        val before = File(ctx.cacheDir, "avant.heic").apply { writeBytes(bytes) }
        val uri = insert(bytes, "IMG_${System.currentTimeMillis()}.HEIC")
        val id = ContentUris.parseId(uri).toString()
        log("mime=" + ctx.contentResolver.getType(uri) + " exif source: orientation=" + ExifInterface(before.absolutePath).getAttribute(ExifInterface.TAG_ORIENTATION) + " date=" + ExifInterface(before.absolutePath).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) + " gpsbrut=" + ExifInterface(before.absolutePath).getAttribute(ExifInterface.TAG_GPS_LATITUDE) + " gps=" + ExifInterface(before.absolutePath).latLong?.joinToString())

        val sc = ActivityScenario.launch(MainActivity::class.java)
        sc.onActivity { web = it.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as WebView }
        var ready = false
        for (i in 0 until 60) { if (js("typeof S !== 'undefined' && S.order.length > 0") == "true") { ready = true; break }; Thread.sleep(1000) }
        log("moteur éditeur prêt=$ready ; page=" + js("document.body.innerText.slice(0, 200)"))
        assertTrue("éditeur non démarré", ready)

        // 1. visionneuse
        val size = js("A.imageSize('$id')").trim('"')
        log("taille prévue=$size")
        assertEquals("1512,2016", size)
        val view = run("const im = new Image(); im.src = '/media/view/$id'; await im.decode(); return im.naturalWidth + 'x' + im.naturalHeight;")
        log("visionneuse=$view")
        assertEquals("1512x2016", view)

        // 2. éditeur : aperçu net et à l'endroit
        val ed = run("const p = S.all.get('$id'); await openEditor([p]); return (p.preview ? p.preview.width + 'x' + p.preview.height : 'aucun') + ' ' + (RV.img === p.preview);")
        log("éditeur=$ed")
        assertTrue(ed, ed.endsWith("true") && ed.startsWith("1512x2016") || ed.endsWith("true") && ed.substringBefore('x').toInt() < ed.substringAfter('x').substringBefore(' ').toInt())

        // 3. enregistrement en remplaçant
        val saved = run("const p = S.all.get('$id'); diag = { n: 0 }; const s = ensureSettings(p); s.adj.exposure = 25; const r = await nativeRenderSave(p, 'replace'); return r + ' ' + JSON.stringify(diag).replace(/\"/g, '');")
        log("enregistrement=$saved")
        assertTrue(saved, saved.startsWith("ok ") )

        val after = File(ctx.cacheDir, "apres.heic").apply { writeBytes(content(uri)) }
        val s = HeicIo.size(ImageDecoder.createSource(after))
        val ex = ExifInterface(after.absolutePath)
        log("après: heic=${HeicIo.isHeic(after)} ${s.width}x${s.height} ${before.length()} -> ${after.length()} octets, date=${ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)} appareil=${ex.getAttribute(ExifInterface.TAG_MODEL)} orientation=${ex.getAttribute(ExifInterface.TAG_ORIENTATION)} gps=${ex.latLong?.joinToString()}")
        val c0 = corners(before)
        val c1 = corners(after)
        log("couleurs avant=" + hex(c0) + " après=" + hex(c1))
        assertTrue("n'est plus un HEIC", HeicIo.isHeic(after))
        assertEquals(1512, s.width); assertEquals(2016, s.height)
        assertEquals("2024:06:15 14:30:00", ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertNotNull("lieu perdu", ex.latLong)
        assertEquals(43.184, ex.latLong!![0], 0.01)
        for (i in 0 until 4) {
            assertTrue("zone $i pas éclaircie", luma(c1[i]) > luma(c0[i]) + 5)
            val dom = { c: Int -> listOf(Color.red(c), Color.green(c), Color.blue(c)).let { it.indexOf(it.max()) } }
            if (i != 0 && i != 2 || true) if (listOf(Color.red(c0[i]), Color.green(c0[i]), Color.blue(c0[i])).let { it.max() - it.min() } > 40) assertEquals("zone $i mal placée", dom(c0[i]), dom(c1[i]))
        }
        val taken = ctx.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT), null, null, null)!!.use { it.moveToFirst(); "${it.getLong(0)} ${it.getInt(1)}x${it.getInt(2)}" }
        log("galerie Android: date=$taken")
        assertEquals("1718454600000 1512x2016", taken)

        // 4. réouverture : on repart de l'originale
        val again = run("const p = S.all.get('$id'); const b = await decode(await sourceBlob(p, true), 1024); return p.useBackup + ' ' + b.width + 'x' + b.height;")
        log("réouverture=$again")
        assertTrue(again, again.startsWith("true 768x1024"))

        // 5. chemin de secours (photo calculée par la WebView)
        val web2 = run("const p = S.all.get('$id'); const { out } = await renderFull(p); return out.size + ' ' + A.saveImage(p.id, await blobToB64(out), 'replace');")
        log("chemin de secours=$web2")
        assertTrue(web2, web2.endsWith(" ok"))

        // 6. rétablir l'originale, à l'octet près
        assertEquals("ok", js("A.restoreBackup('$id')").trim('"'))
        assertArrayEquals("originale différente", bytes, content(uri))
        log("originale rétablie à l'identique")

        // 7. mode copie : JPEG à côté, originale intacte
        val copy = run("const p = S.all.get('$id'); return await nativeRenderSave(p, 'copy');")
        log("copie=$copy")
        assertEquals("ok:copy", copy)
        assertArrayEquals("originale modifiée", bytes, content(uri))
        log("TOUT EST BON")
        sc.close()
    }
}
