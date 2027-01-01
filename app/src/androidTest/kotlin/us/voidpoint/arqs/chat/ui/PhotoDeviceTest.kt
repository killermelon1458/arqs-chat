package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.ui.logic.Part

/** Parts of photos as the phone's own decoder reads them, which a test on a computer cannot show. */
class PhotoDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val folder = File(instrumentation.targetContext.cacheDir, "photo-test").apply { mkdirs() }
    private val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)

    @After fun clear() { folder.deleteRecursively() }

    private fun say(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("lab", text) })
    private fun near(a: Int, b: Int, by: Int = 45) =
        abs(Color.red(a) - Color.red(b)) < by && abs(Color.green(a) - Color.green(b)) < by && abs(Color.blue(a) - Color.blue(b)) < by

    @Test fun aPartIsWhereItIsSeen() {
        val bitmap = Bitmap.createBitmap(3200, 2400, Bitmap.Config.ARGB_8888)
        colors.forEachIndexed { i, color ->
            val x = i % 2 * 1600f
            val y = i / 2 * 1200f
            Canvas(bitmap).drawRect(x, y, x + 1600, y + 1200, Paint().apply { this.color = color })
        }
        for ((format, orientations) in listOf(Bitmap.CompressFormat.JPEG to 1..8, Bitmap.CompressFormat.PNG to 1..1, Bitmap.CompressFormat.WEBP to 1..1)) {
            for (orientation in orientations) {
                val file = File(folder, "f-$format$orientation")
                file.outputStream().use { bitmap.compress(format, 90, it) }
                if (orientation != 1) ExifInterface(file.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "$orientation"); saveAttributes() }
                PhotoFile.of(file)!!.use { compare(it, it.whole(1024)!!, "$format $orientation", 45) }
            }
        }
    }

    /** Each of nine places shows the same whether it is read as a part or seen in the whole. */
    private fun compare(photo: PhotoFile, whole: Bitmap, what: String, by: Int): Int {
        var agree = 0
        for (x in 1..3) for (y in 1..3) {
            val at = .25f * x - .07f to .25f * y - .07f
            val part = photo.part(Part(at.first - .02f, at.second - .02f, at.first + .02f, at.second + .02f), 300, 300)!!
            val a = average(part, 0, 0, part.width, part.height)
            val w = (whole.width * .04f).toInt()
            val h = (whole.height * .04f).toInt()
            val b = average(whole, (whole.width * (at.first - .02f)).toInt(), (whole.height * (at.second - .02f)).toInt(), w, h)
            if (near(a, b, by)) agree++
        }
        assertEquals(what, 9, agree)
        return agree
    }

    private fun average(bitmap: Bitmap, left: Int, top: Int, width: Int, height: Int): Int {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, left, top, width, height)
        return Color.rgb(pixels.sumOf { Color.red(it) } / pixels.size, pixels.sumOf { Color.green(it) } / pixels.size, pixels.sumOf { Color.blue(it) } / pixels.size)
    }

    /** For the files in the cache folder "lab", which may be private: only sizes and times are told. */
    /** Given a very large HEIC in the lab. */
    @Test fun aLargeHeicStaysAFileWhileThePhoneHasLittleMemory() {
        val file = File(instrumentation.targetContext.cacheDir, "lab").listFiles().orEmpty().firstOrNull { "cam150" in it.name }
        org.junit.Assume.assumeTrue(file != null && android.os.Build.VERSION.SDK_INT >= 28)
        val real = PhotoFile.freeMemory
        try {
            PhotoFile.freeMemory = { 900_000_000 }
            PhotoFile.of(file!!)!!.use { org.junit.Assert.assertNull(it.whole(1024)) }
            PhotoFile.freeMemory = real
            say("free by its own account: ${real() / 1_000_000} MB")
            PhotoFile.of(file)!!.use { org.junit.Assert.assertNotNull(it.whole(1024)) }
        } finally { PhotoFile.freeMemory = real }
    }

    @Test fun filesOfTheLab() {
        for (file in File(instrumentation.targetContext.cacheDir, "lab").listFiles().orEmpty().sorted()) {
            val kept = File(folder, "kept-${file.name}")
            val before = Debug.getNativeHeapAllocatedSize()
            var most = before
            var going = true
            val watch = thread { while (going) { most = maxOf(most, Debug.getNativeHeapAllocatedSize()); Thread.sleep(8) } }
            fun <T> timed(work: () -> T): Pair<T, Long> = SystemClock.elapsedRealtime().let { start -> work() to SystemClock.elapsedRealtime() - start }
            val (made, first) = timed { preview(StoredPhoto(file, null, kept)) }
            val (_, again) = timed { preview(StoredPhoto(file, null, kept)) }
            val photo = PhotoFile.of(file)
            if (made == null || photo == null) {
                going = false; watch.join()
                say("${file.name}: stays a file, told in $first ms")
                continue
            }
            photo.use {
                val (whole, open) = timed { it.whole(4096)!! }
                // Android's own way of showing it, as a second opinion.
                val own = if (it.raw || "heic" !in file.name) null else BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 16 })
                if (own != null) {
                    val small = it.whole(1024)!!
                    assertTrue("strips", near(average(own, 0, 0, own.width, own.height), average(small, 0, 0, small.width, small.height), 6))
                }
                compare(it, whole, file.name, 30)
                val parts = listOf(0f, .45f, .9f).map { y -> timed { it.part(Part(.4f, y, .5f, y + .1f), 1440, 2560)!!.recycle() }.second }
                going = false; watch.join()
                say("${file.name} ${if (it.raw) "RAW " else ""}${it.size}: preview $first ms, kept $again ms (${File(kept, "preview").length() / 1024} KB), opened $open ms ${whole.width}x${whole.height}, parts $parts ms, at most ${(most - before) shr 20} MB")
            }
        }
    }
}
