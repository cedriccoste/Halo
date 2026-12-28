package fr.cedriccoste.retouchelot

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random

@RunWith(AndroidJUnit4::class)
class ExifTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private fun log(s: String) { Log.i("HALOTEST", s) }

    @Test fun exif() {
        for (n in listOf("iphone.heic", "v2.heic", "v3.heic", "gps.jpg", "gps1.jpg", "pil.jpg")) {
            val f = File(ins.targetContext.cacheDir, n)
            ins.context.assets.open(n).use { i -> f.outputStream().use { i.copyTo(it) } }
            val e = ExifInterface(f.absolutePath)
            val a = android.media.ExifInterface(f.absolutePath)
            var m = ""
            if (n.endsWith("heic")) MediaMetadataRetriever().let { it.setDataSource(f.absolutePath); m = " offset=" + it.extractMetadata(33) + " long=" + it.extractMetadata(34); it.release() }
            log("$n androidx ref=${e.getAttribute("GPSLatitudeRef")} lat=${e.getAttribute("GPSLatitude")} ll=${e.latLong?.joinToString()} | android ref=${a.getAttribute("GPSLatitudeRef")} lat=${a.getAttribute("GPSLatitude")}$m taille=${f.length()}")
        }
    }

    @Test fun ecriture() {
        val f = File(ins.targetContext.cacheDir, "w.jpg")
        fun neuf() { val b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888); PhotoEngine.writeJpeg(b, f) }
        fun lire(t: String) {
            val e = ExifInterface(f.absolutePath); val a = android.media.ExifInterface(f.absolutePath)
            log("$t : androidx ll=${e.latLong?.joinToString()} brut=${e.getAttribute("GPSLatitude")} | android ref=${a.getAttribute("GPSLatitudeRef")} lat=${a.getAttribute("GPSLatitude")} date=${a.getAttribute("DateTimeOriginal")}")
        }
        neuf(); ExifInterface(f.absolutePath).apply { setLatLong(43.2, 3.1); saveAttributes() }; lire("androidx setLatLong")
        neuf(); android.media.ExifInterface(f.absolutePath).apply { setAttribute("GPSLatitude", "43/1,11/1,300/100"); setAttribute("GPSLatitudeRef", "N"); setAttribute("GPSLongitude", "3/1,0/1,1200/100"); setAttribute("GPSLongitudeRef", "E"); saveAttributes() }; lire("android setAttribute")
        neuf(); ExifInterface(f.absolutePath).apply { setAttribute("GPSLatitude", "43/1,11/1,300/100"); setAttribute("GPSLatitudeRef", "N"); setAttribute("GPSLongitude", "3/1,0/1,1200/100"); setAttribute("GPSLongitudeRef", "E"); setAttribute("DateTimeOriginal", "2024:06:15 14:30:00"); saveAttributes() }; lire("androidx setAttribute")
    }

    /** Qualité de l'encodage HEIC sur une image détaillée. */
    @Test fun qualite() {
        val w = 2000; val h = 1500
        val r = Random(3)
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = (128 + 60 * Math.sin(x / 7.0) * Math.cos(y / 11.0) + 30 * Math.sin((x + y) / 90.0) + r.nextInt(9) - 4).toInt().coerceIn(0, 255)
            (255 shl 24) or (v shl 16) or (((v * 3 / 4) + 40).coerceIn(0, 255) shl 8) or (255 - v)
        }
        val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val out = File(ins.targetContext.cacheDir, "q.heic")
        HeicIo.encode(b, null, false, out)
        val back = HeicIo.decode(ImageDecoder.createSource(out), 9000)
        val p2 = IntArray(w * h); back.getPixels(p2, 0, w, 0, 0, w, h)
        var se = 0.0
        for (i in px.indices) { val d = ((px[i] shr 8) and 255) - ((p2[i] shr 8) and 255); se += d * d }
        val psnr = 10 * Math.log10(255.0 * 255.0 / (se / px.size))
        log("qualité: PSNR=%.1f dB, %d octets (%.2f bit/px)".format(psnr, out.length(), out.length() * 8.0 / px.size))
        assertTrue(psnr > 34)
    }
}
