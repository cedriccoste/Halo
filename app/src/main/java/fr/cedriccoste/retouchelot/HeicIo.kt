package fr.cedriccoste.retouchelot

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import java.io.File
import java.io.InputStream

/**
 * Lecture et écriture des photos HEIC / HEIF (iPhone, et téléphones Android en mode « haute efficacité »).
 *
 * La WebView ne sait pas lire ce format : tout passe par les décodeurs et l'encodeur du téléphone.
 * ImageDecoder redresse lui-même la photo : il ne faut donc jamais lui réappliquer l'orientation EXIF.
 */
object HeicIo {

    private val brands = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1")

    /** Reconnaît le format au contenu, pas au nom (un .jpg peut être un HEIC renommé, et inversement). */
    fun isHeic(input: InputStream?): Boolean = input?.use { s ->
        val b = ByteArray(12)
        var n = 0
        while (n < 12) { val r = s.read(b, n, 12 - n); if (r < 0) break; n += r }
        n == 12 && String(b, 4, 4, Charsets.ISO_8859_1) == "ftyp" && String(b, 8, 4, Charsets.ISO_8859_1) in brands
    } ?: false

    fun isHeic(f: File): Boolean = isHeic(f.inputStream())

    fun isHeicMime(mime: String?): Boolean = mime == "image/heic" || mime == "image/heif"

    private class HeaderOnly(val size: Size) : RuntimeException()

    /** Dimensions de la photo redressée, sans la décoder. */
    fun size(src: ImageDecoder.Source): Size = try {
        ImageDecoder.decodeBitmap(src) { _, info, _ -> throw HeaderOnly(info.size) }.let { Size(it.width, it.height) }
    } catch (h: HeaderOnly) { h.size }

    /** Photo redressée, en sRGB 8 bits, réduite si besoin pour que son grand côté ne dépasse pas maxSide. */
    fun decode(src: ImageDecoder.Source, maxSide: Int): Bitmap {
        val bmp = ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val (w, h) = fit(info.size.width, info.size.height, maxSide)
            if (w != info.size.width || h != info.size.height) d.setTargetSize(w, h)
        }
        if (bmp.config == Bitmap.Config.ARGB_8888) return bmp
        val r = bmp.copy(Bitmap.Config.ARGB_8888, false)       // photos 10 bits
        bmp.recycle()
        return r
    }

    fun fit(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        val k = minOf(1.0, maxSide.toDouble() / maxOf(w, h))
        return Pair(Math.round(w * k).toInt(), Math.round(h * k).toInt())
    }

    /** Bloc EXIF (« Exif\0\0 » + TIFF) d'un JPEG : ExifInterface ne sait pas écrire dans un HEIC, HeifWriter prend ce bloc. */
    fun exifBlock(jpeg: File): ByteArray? {
        val b = jpeg.readBytes()
        fun u8(i: Int) = b[i].toInt() and 255
        var i = 2
        while (i + 10 < b.size && u8(i) == 0xFF) {
            val m = u8(i + 1)
            val len = (u8(i + 2) shl 8) or u8(i + 3)
            if (m == 0xDA) break
            if (m == 0xE1 && String(b, i + 4, 4, Charsets.ISO_8859_1) == "Exif") return b.copyOfRange(i + 4, i + 2 + len)
            i += 2 + len
        }
        return null
    }

    /**
     * Écrit `bmp` en HEIC puis relit le résultat pour le contrôler : en cas de doute on lève une exception,
     * et l'appelant n'a encore rien touché à la photo de l'utilisateur.
     */
    fun encode(bmp: Bitmap, exif: ByteArray?, needsGps: Boolean, out: File) {
        // l'encodeur vidéo travaille sur des dimensions paires
        val w = bmp.width and 1.inv()
        val h = bmp.height and 1.inv()
        val src = if (w == bmp.width && h == bmp.height) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
        try {
            out.delete()
            val writer = HeifWriter.Builder(out.absolutePath, w, h, HeifWriter.INPUT_MODE_BITMAP)
                .setQuality(93)
                .setMaxImages(1)
                .build()
            try {
                writer.start()
                writer.addBitmap(src)
                if (exif != null) writer.addExifData(0, exif, 0, exif.size)
                writer.stop(45_000)
            } finally {
                writer.close()
            }
            check(src, out, needsGps)
        } finally {
            if (src !== bmp) src.recycle()
        }
    }

    private fun check(src: Bitmap, out: File, needsGps: Boolean) {
        val s = size(ImageDecoder.createSource(out))
        if (s.width != src.width || s.height != src.height) throw IllegalStateException("HEIC : taille ${s.width}x${s.height}")
        val back = decode(ImageDecoder.createSource(out), 1024)
        try {
            val a = means(src)
            val b = means(back)
            var worst = 0
            for (i in a.indices) worst = maxOf(worst, Math.abs(a[i] - b[i]))
            if (worst > 24) throw IllegalStateException("HEIC : couleurs différentes ($worst)")
        } finally {
            back.recycle()
        }
        if (needsGps && ExifInterface(out.absolutePath).latLong == null) throw IllegalStateException("HEIC : lieu perdu")
    }

    /** Couleur moyenne de 4x4 zones (R, V, B). */
    private fun means(b: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(b, 64, 64, true)
        val px = IntArray(64 * 64)
        small.getPixels(px, 0, 64, 0, 0, 64, 64)
        if (small !== b) small.recycle()
        val sum = IntArray(48)
        for (y in 0 until 64) for (x in 0 until 64) {
            val c = px[y * 64 + x]
            val z = ((y / 16) * 4 + x / 16) * 3
            sum[z] += (c shr 16) and 255
            sum[z + 1] += (c shr 8) and 255
            sum[z + 2] += c and 255
        }
        return IntArray(48) { sum[it] / 256 }
    }
}
