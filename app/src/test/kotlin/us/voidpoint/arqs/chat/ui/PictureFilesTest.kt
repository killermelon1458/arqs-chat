package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.PicturePart

/** Android 8 reads with BitmapFactory, later versions with ImageDecoder. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [26, 34])
class PictureFilesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val files = PictureFiles(context)
    private val folder = File(context.cacheDir, "pictures")

    /** Red, green, blue and yellow quarters, from the top left as one reads. */
    private fun quarters(width: Int, height: Int, config: Bitmap.Config = Bitmap.Config.ARGB_8888) = Bitmap.createBitmap(width, height, config).also {
        val canvas = Canvas(it)
        listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { index, color ->
            val x = index % 2 * width / 2f
            val y = index / 2 * height / 2f
            canvas.drawRect(x, y, x + width / 2f, y + height / 2f, Paint().apply { this.color = color })
        }
    }

    private fun Bitmap.bytes(format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG) =
        ByteArrayOutputStream().also { compress(format, 95, it) }.toByteArray()

    private fun add(bytes: ByteArray) = files.add { ByteArrayInputStream(bytes) }
    private fun name(color: Int) = when {
        Color.red(color) > 180 && Color.green(color) > 180 && Color.blue(color) > 180 -> "white"
        Color.red(color) > 180 && Color.green(color) > 180 -> "yellow"
        Color.red(color) > 180 -> "red"
        Color.green(color) > 180 -> "green"
        Color.blue(color) > 180 -> "blue"
        else -> "other"
    }
    private fun Bitmap.corners() = listOf(.2f to .2f, .8f to .2f, .2f to .8f, .8f to .8f).map { (x, y) -> name(getPixel((width * x).toInt(), (height * y).toInt())) }
    private fun problem(open: () -> InputStream?): String? = try {
        files.add(open); null
    } catch (problem: PictureProblem) {
        problem.message
    }.also { assertTrue("nothing is left behind", folder.listFiles().orEmpty().isEmpty()) }

    private val right = listOf("red", "green", "blue", "yellow")

    @Test fun everyShapeIsKeptWholeAndCutSquare() {
        val sizes = mapOf(
            (300 to 900) to (300 to 900), (900 to 300) to (900 to 300), (4 to 2) to (4 to 2), (1 to 1) to (1 to 1),
            (6000 to 4000) to (2048 to 1365), (4097 to 8) to (2048 to 4), (3000 to 3000) to (2048 to 2048),
        )
        for ((made, kept) in sizes) {
            val name = add(quarters(made.first, made.second, Bitmap.Config.RGB_565).bytes())
            val whole = files.open(name)!!
            assertEquals("$made", kept, whole.width to whole.height)
            val input = files.finish(name, PicturePart.Middle)!!
            val square = input.copyBytes().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            assertEquals("$made", minOf(kept.first, kept.second, 512), square.width)
            assertEquals("$made", square.width, square.height)
            if (square.width > 100) assertEquals("$made", right, square.corners())
            assertArrayEquals(files.file(name).readBytes(), input.copyWhole())
        }
    }

    @Test fun onlyTheChosenPartIsInTheSquare() {
        val name = add(quarters(1200, 800).bytes())
        val whole = files.open(name)!!
        val parts = mapOf(PicturePart(.2f, .2f, 4f) to "red", PicturePart(.8f, .2f, 4f) to "green", PicturePart(.2f, .8f, 4f) to "blue", PicturePart(.8f, .8f, 4f) to "yellow")
        for ((part, color) in parts) {
            val square = PictureFiles.cut(whole, part)
            assertEquals(200, square.width)
            for (x in 0 until 200 step 9) for (y in 0 until 200 step 9) assertEquals("$part at $x $y", color, name(square.getPixel(x, y)))
        }
    }

    /** Robolectric's Android 8 cannot read what a camera notes; PictureDeviceTest does the same on a phone. */
    @Config(sdk = [34])
    @Test fun theCamerasRotationIsAppliedOnceAndNothingElseOfTheFileIsKept() {
        // Stored so that the picture looks right only once the orientation is applied.
        val turned = mapOf(
            1 to listOf(0, 1, 2, 3), 2 to listOf(1, 0, 3, 2), 3 to listOf(3, 2, 1, 0), 4 to listOf(2, 3, 0, 1),
            5 to listOf(0, 2, 1, 3), 6 to listOf(1, 3, 0, 2), 7 to listOf(3, 1, 2, 0), 8 to listOf(2, 0, 3, 1),
        )
        for ((orientation, places) in turned) {
            val swapped = orientation >= 5
            val stored = Bitmap.createBitmap(if (swapped) 400 else 600, if (swapped) 600 else 400, Bitmap.Config.ARGB_8888)
            val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
            places.forEachIndexed { index, color ->
                val x = index % 2 * stored.width / 2f
                val y = index / 2 * stored.height / 2f
                Canvas(stored).drawRect(x, y, x + stored.width / 2f, y + stored.height / 2f, Paint().apply { this.color = colors[color] })
            }
            val name = add(withExif(stored.bytes(), orientation))
            val whole = files.open(name)!!
            assertEquals("orientation $orientation", 600 to 400, whole.width to whole.height)
            assertEquals("orientation $orientation", right, whole.corners())
            val input = files.finish(name, PicturePart.Middle)!!
            for (kept in listOf(input.copyBytes(), input.copyWhole()!!)) {
                for (word in listOf("Exif", "SecretCamera")) assertFalse(word in String(kept, Charsets.ISO_8859_1))
            }
        }
    }

    /** As a camera writes it: the orientation and the maker, in a segment right after the start. */
    private fun withExif(jpeg: ByteArray, orientation: Int): ByteArray {
        val maker = "SecretCamera\u0000\u0000".toByteArray()
        val tiff = ByteBuffer.allocate(8 + 2 + 24 + 4 + maker.size)
            .put("MM".toByteArray()).putShort(42).putInt(8).putShort(2)
            .putShort(0x010F).putShort(2).putInt(maker.size - 1).putInt(38)
            .putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
            .putInt(0).put(maker).array()
        val body = "Exif\u0000\u0000".toByteArray() + tiff
        return jpeg.copyOf(2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte()) + ByteBuffer.allocate(2).putShort((body.size + 2).toShort()).array() + body +
            jpeg.copyOfRange(2, jpeg.size)
    }

    @Test fun transparentPlacesBecomeWhite() {
        val picture = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        Canvas(picture).drawRect(0f, 0f, 100f, 200f, Paint().apply { color = Color.RED })
        assertEquals(listOf("red", "white", "red", "white"), files.open(add(picture.bytes(Bitmap.CompressFormat.PNG)))!!.corners())
    }

    @Test fun aFileAboveTheOldLimitIsRead() {
        val noise = Bitmap.createBitmap(2400, 1800, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(1)
        noise.setPixels(IntArray(2400 * 1800) { random.nextInt() or (0xFF shl 24) }, 0, 2400, 0, 0, 2400, 1800)
        val bytes = noise.bytes(Bitmap.CompressFormat.PNG)
        assertTrue("${bytes.size}", bytes.size > 8_388_608)
        val input = files.finish(add(bytes), PicturePart.Middle)!!
        assertEquals(512, input.copyBytes().let { BitmapFactory.decodeByteArray(it, 0, it.size) }.width)
    }

    @Test fun whatIsNoPictureOrTooMuchIsRefusedInWords() {
        assertEquals("That picture could not be read.", problem { null })
        assertEquals("That picture could not be read.", problem { throw java.io.IOException() })
        assertEquals("That picture could not be read.", problem { object : InputStream() { override fun read(): Int = throw java.io.IOException() } })
        for (bytes in listOf(ByteArray(0), byteArrayOf(1, 2, 3), "<svg/>".toByteArray())) {
            assertEquals("That picture format is not supported.", problem { ByteArrayInputStream(bytes) })
        }
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len
        }
        assertEquals("That picture is too large for this phone to open.", problem { endless })
        // It only says that it is huge. Nothing of that size may be set up for it.
        assertEquals("That picture is too large for this phone to open.", problem { ByteArrayInputStream(pngOf(30_000, 30_000)) })
        val cut = quarters(600, 600).bytes(Bitmap.CompressFormat.PNG).let { it.copyOf(it.size / 2) }
        runCatching { files.finish(add(cut), PicturePart.Middle) }.exceptionOrNull()?.let { assertTrue(it is PictureProblem) }
    }

    private fun pngOf(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val body = type.toByteArray() + data
            out.write(ByteBuffer.allocate(4).putInt(data.size).array()); out.write(body)
            out.write(ByteBuffer.allocate(4).putInt(CRC32().apply { update(body) }.value.toInt()).array())
        }
        chunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(6).put(0).put(0).put(0).array())
        chunk("IDAT", ByteArray(12)); chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    @Test fun aProgressiveJpegIsToldFromACamerasOne() {
        fun file(bytes: ByteArray) = File.createTempFile("kind", ".jpg").apply { writeBytes(bytes) }
        val plain = quarters(64, 64).bytes()
        assertFalse(PictureFiles.isProgressive(file(plain)))
        val start = (0 until plain.size - 1).first { plain[it] == 0xFF.toByte() && plain[it + 1] == 0xC0.toByte() }
        assertTrue(PictureFiles.isProgressive(file(plain.copyOf().also { it[start + 1] = 0xC2.toByte() })))
        assertTrue(PictureFiles.isProgressive(file(byteArrayOf(1, 2, 3))))
        assertTrue(PictureFiles.isProgressive(file(plain.copyOf(20))))
    }

    @Test fun onlyWhatIsStillNeededStays() {
        val one = add(quarters(40, 40).bytes())
        val two = add(quarters(40, 40).bytes())
        files.keepOnly(listOf(two))
        assertEquals(listOf(two), folder.list()!!.toList())
        assertNull(files.finish(one, PicturePart.Middle))
    }
}
