package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.concurrent.thread
import org.junit.Test

/** What the phone's own decoders cost, for the files put into the cache folder "lab". */
class PhotoLabTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun say(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("lab", text) })
    private fun available() = File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }.filter { it.isDigit() }.toLong() / 1024

    private fun measure(what: String, work: () -> Any?) {
        System.gc(); Thread.sleep(300)
        val before = Debug.getNativeHeapAllocatedSize() + Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val device = available()
        var most = before; var least = device; var going = true
        val watch = thread {
            while (going) {
                most = maxOf(most, Debug.getNativeHeapAllocatedSize() + Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() })
                least = minOf(least, available()); Thread.sleep(8)
            }
        }
        val start = SystemClock.elapsedRealtime()
        val result = try { work() } catch (e: Throwable) { e.javaClass.simpleName + " " + e.message?.take(60) }
        val took = SystemClock.elapsedRealtime() - start
        going = false; watch.join()
        val shown = if (result is Bitmap) "${result.width}x${result.height}" else "$result"
        (result as? Bitmap)?.recycle()
        say("$what: $took ms, app +${(most - before) shr 20} MB, device -${device - least} MB, $shown")
    }

    @Test fun lab() {
        val only = InstrumentationRegistry.getArguments().getString("only")
        for (file in File(instrumentation.targetContext.cacheDir, "lab").listFiles()!!.sorted()) {
            if (only != null && only !in file.name) continue
            val n = file.name
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            measure("$n bounds") { BitmapFactory.decodeFile(file.path, bounds); "${bounds.outWidth}x${bounds.outHeight} ${bounds.outMimeType}" }
            if (bounds.outWidth <= 0) continue
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
            measure("$n factory /$sample") { BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) }
            if (Build.VERSION.SDK_INT >= 28) {
                measure("$n decoder /$sample") {
                    Newer.decode(file, sample)
                }
                if ("heic" in n) {
                    measure("$n thumbnail") { ExifInterface(file.path).let { "${it.thumbnailBitmap?.width} turned ${it.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)}" } }
                    if (Build.VERSION.SDK_INT >= 29) measure("$n small") { android.media.ThumbnailUtils.createImageThumbnail(file, android.util.Size(1024, 1024), null) }
                }
            }
            var region: BitmapRegionDecoder? = null
            measure("$n region open") { region = file.inputStream().use { BitmapRegionDecoder.newInstance(it.fd, false) }; "${region?.width}x${region?.height}" }
            val d = region ?: continue
            val w = minOf(1440, d.width); val h = minOf(2560, d.height)
            for ((place, y) in listOf("top" to 0, "middle" to (d.height - h) / 2, "end" to d.height - h)) {
                measure("$n region $place 1:1") { d.decodeRegion(Rect((d.width - w) / 2, y, (d.width - w) / 2 + w, y + h), null) }
            }
            measure("$n region half /4") { d.decodeRegion(Rect(d.width / 4, d.height / 4, d.width * 3 / 4, d.height * 3 / 4), BitmapFactory.Options().apply { inSampleSize = sample / 2 }) }
            measure("$n in strips") {
                val out = Bitmap.createBitmap(d.width / sample, d.height / sample, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(out)
                for (y in 0 until d.height step 2048) {
                    val part = d.decodeRegion(Rect(0, y, d.width, minOf(d.height, y + 2048)), BitmapFactory.Options().apply { inSampleSize = sample })
                    canvas.drawBitmap(part, 0f, y / sample.toFloat(), null); part.recycle()
                }
                out
            }
            d.recycle()
        }
    }
}

/** Apart, as Android 8 cannot even load a class that names these. */
private object Newer {
    @androidx.annotation.RequiresApi(28)
    fun decode(file: File, sample: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, _, _ ->
        d.setTargetSampleSize(sample)
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}
