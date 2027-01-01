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
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.PicturePart

/** Pictures as large as phones make them, read by the phone's own decoder. Made up here; none of the user's is touched. */
class PictureDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val files = PictureFiles(context)

    /** Red, green, blue and yellow quarters. */
    private fun make(width: Int, height: Int, format: Bitmap.CompressFormat, orientation: Int = 1): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        // Stored so that the picture looks right only once the orientation is applied.
        val places = listOf(
            listOf(0, 1, 2, 3), listOf(1, 0, 3, 2), listOf(3, 2, 1, 0), listOf(2, 3, 0, 1),
            listOf(0, 2, 1, 3), listOf(1, 3, 0, 2), listOf(3, 1, 2, 0), listOf(2, 0, 3, 1),
        )[orientation - 1]
        places.forEachIndexed { index, color ->
            val x = index % 2 * width / 2f
            val y = index / 2 * height / 2f
            Canvas(bitmap).drawRect(x, y, x + width / 2f, y + height / 2f, Paint().apply { this.color = colors[color] })
        }
        val file = File(context.cacheDir, "made.${format.name.lowercase()}")
        file.outputStream().use { bitmap.compress(format, 95, it) }
        bitmap.recycle()
        if (orientation != 1) ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "$orientation")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "48/1,51/1,29/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            saveAttributes()
        }
        return file
    }

    private fun check(width: Int, height: Int, format: Bitmap.CompressFormat, orientation: Int = 1) {
        val file = make(width, height, format, orientation)
        try {
            System.gc()
            val before = Debug.getNativeHeapAllocatedSize()
            var most = before
            var going = true
            val watch = thread { while (going) { most = maxOf(most, Debug.getNativeHeapAllocatedSize()); Thread.sleep(5) } }
            val start = SystemClock.elapsedRealtime()
            val name = files.add { file.inputStream() }
            val took = SystemClock.elapsedRealtime() - start
            going = false
            watch.join()
            val whole = files.open(name)!!
            val turned = orientation >= 5
            assertEquals(turned, whole.height > whole.width)
            assertTrue("${whole.width} x ${whole.height}", maxOf(whole.width, whole.height) in minOf(maxOf(width, height), 1600)..2048)
            val input = files.finish(name, PicturePart(.25f, .25f, 3f))!!
            val square = input.copyBytes().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            assertEquals(minOf(512, minOf(whole.width, whole.height) / 3).toFloat(), square.width.toFloat(), 1f)
            listOf(.75f to .25f, .25f to .75f, .75f to .75f).zip(listOf(Color.GREEN, Color.BLUE, Color.YELLOW)).forEach { (at, color) ->
                val seen = PictureFiles.cut(whole, PicturePart(at.first, at.second, 3f)).let { it.getPixel(it.width / 2, it.height / 2) }
                for (part in listOf<(Int) -> Int>({ Color.red(it) }, { Color.green(it) }, { Color.blue(it) })) assertEquals("orientation $orientation at $at", part(color).toFloat(), part(seen).toFloat(), 25f)
            }
            for (x in listOf(5, square.width / 2, square.width - 5)) square.getPixel(x, x).let { assertTrue("$x", Color.red(it) > 200 && Color.green(it) < 60) }
            assertNull(ExifInterface(files.file(name).path).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            instrumentation.sendStatus(0, Bundle().apply {
                putString("lab", "$format $width x $height, ${file.length() / 1024} KB: $took ms, at most ${(most - before) / 1_048_576} MB, kept ${whole.width} x ${whole.height}")
            })
        } finally {
            file.delete()
            files.keepOnly(emptyList())
        }
    }

    @Test fun aPhotoOf48Megapixels() = check(8000, 6000, Bitmap.CompressFormat.JPEG, orientation = 6)
    @Test fun aPhotoOf108Megapixels() = check(12_000, 9000, Bitmap.CompressFormat.JPEG)
    @Test fun aLargeDrawing() = check(7000, 7000, Bitmap.CompressFormat.PNG)
    @Test fun everyWayACameraCanBeHeld() = (1..8).forEach { check(1200, 900, Bitmap.CompressFormat.JPEG, it) }
    @Test fun aPhotoOf12Megapixels() = check(4032, 3024, Bitmap.CompressFormat.JPEG, orientation = 6)
}
