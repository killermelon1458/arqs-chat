package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.ui.logic.Part
import us.voidpoint.arqs.chat.ui.logic.stored

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoFileTest {
    private val folder = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "files/photo-test")
    private val file = File(folder, "f-1")
    private val kept = File(folder, "kept/f-1")
    private val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)

    @Before fun clear() { folder.deleteRecursively(); folder.mkdirs() }

    private fun picture(width: Int, height: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        colors.forEachIndexed { i, color ->
            val x = i % 2 * width / 2f
            val y = i / 2 * height / 2f
            Canvas(bitmap).drawRect(x, y, x + width / 2f, y + height / 2f, Paint().apply { this.color = color })
        }
        return ByteArrayOutputStream().also { bitmap.compress(format, 95, it) }.toByteArray()
    }

    private fun turned(jpeg: ByteArray, orientation: Int): ByteArray {
        val block = "Exif\u0000\u0000MM\u0000*".toByteArray() + byteArrayOf(0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)
        return jpeg.copyOf(2) + byteArrayOf(-1, 0xe1.toByte(), 0, (block.size + 2).toByte()) + block + jpeg.copyOfRange(2, jpeg.size)
    }

    /** A raw photo with nothing but its preview; the raw data itself is not needed for showing it. */
    private fun dng(preview: ByteArray?, orientation: Int = 6): ByteArray {
        val fields = listOfNotNull(
            preview?.let { intArrayOf(259, 3, 1, 7 shl 16) }, preview?.let { intArrayOf(273, 4, 1, 100) },
            intArrayOf(274, 3, 1, orientation shl 16), preview?.let { intArrayOf(279, 4, 1, it.size) }, intArrayOf(50706, 1, 4, 0x01040000),
        )
        val out = ByteBuffer.allocate(100 + (preview?.size ?: 0)).put("MM\u0000*".toByteArray()).putInt(8).putShort(fields.size.toShort())
        fields.forEach { out.putShort(it[0].toShort()).putShort(it[1].toShort()).putInt(it[2]).putInt(it[3]) }
        out.putInt(0).position(100)
        preview?.let { out.put(it) }
        return out.array()
    }

    private fun near(expected: Int, seen: Int) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
        .all { kotlin.math.abs(it(expected) - it(seen)) < 40 }

    private fun corners(bitmap: Bitmap) = listOf(.1f to .1f, .9f to .1f, .1f to .9f, .9f to .9f).map { (x, y) ->
        val seen = bitmap.getPixel((bitmap.width * x).toInt(), (bitmap.height * y).toInt())
        colors.indexOfFirst { near(it, seen) }
    }

    @Test fun aPartIsWhereItIsSeenForEveryWayTheCameraWasHeld() {
        for (orientation in 1..8) {
            file.writeBytes(turned(picture(1200, 800), orientation))
            PhotoFile.of(file)!!.use { photo ->
                assertEquals(orientation >= 5, photo.size.height > photo.size.width)
                val whole = photo.whole(4096)!!
                assertEquals(photo.size.width to photo.size.height, whole.width to whole.height)
                val seen = corners(whole)
                assertEquals(setOf(0, 1, 2, 3), seen.toSet())
                // Which quarter as stored is seen there. Reading such a part for real is tested on a phone, as Robolectric cannot.
                listOf(0f to 0f, .5f to 0f, 0f to .5f, .5f to .5f).forEachIndexed { i, (x, y) ->
                    val place = Part(x + .1f, y + .1f, x + .4f, y + .4f).stored(orientation)
                    val quarter = (if (place.left >= .5f) 1 else 0) + if (place.top >= .5f) 2 else 0
                    assertEquals("$orientation $i", seen[i], quarter)
                    assertEquals(.3f, place.right - place.left, .001f)
                }
            }
        }
        assertEquals(Part(.25f, .5f, .5f, 1f), Part(0f, .25f, .5f, .5f).stored(6))
    }

    @Test fun ofARawPhotoThePictureInsideIsShown() {
        file.writeBytes(dng(picture(1200, 800)))
        PhotoFile.of(file)!!.use {
            assertTrue(it.raw)
            assertEquals(800 to 1200, it.size.width to it.size.height)
            assertEquals(listOf(2, 0, 3, 1), corners(it.whole(4096)!!))
        }
        file.writeBytes(dng(null))
        assertNull("nothing inside to show", PhotoFile.of(file))
    }

    @Test fun whatCostsTooMuchIsToldFromTheHeader() {
        val small = picture(1200, 800)
        fun sized(width: Int, height: Int) = small.copyOf().also { bytes ->
            val at = bytes.indices.first { bytes[it] == (-1).toByte() && bytes[it + 1] == 0xc0.toByte() } + 5
            ByteBuffer.wrap(bytes, at, 4).putShort(height.toShort()).putShort(width.toShort())
        }
        assertNotNull(PhotoFile.of(sized(16_320, 12_240)))
        assertNull("over 210 megapixels", PhotoFile.of(sized(17_000, 12_400)))
        assertNull(PhotoFile.of(ByteArray(0)))
        assertNull(PhotoFile.of("no picture at all".toByteArray()))
        assertNull(PhotoFile.of("II*\u0000 broken raw".toByteArray()))
    }

    @Test fun aPreviewIsMadeOnceAndKept() {
        file.writeBytes(picture(3000, 2000))
        val stored = StoredPhoto(file, null, kept)
        val made = preview(stored)!!
        assertEquals(750, made.image.width)
        assertEquals(listOf("preview"), kept.list()!!.toList())
        // It is not read again: what is kept is shown even though the file now holds something else.
        file.writeBytes(picture(100, 100))
        assertEquals(750, preview(stored)!!.image.width)
        File(kept, "preview").writeText("damaged")
        assertEquals(100, preview(stored)!!.image.width)
    }

    @Test fun aSmallPhotoKeepsNothingAndARawOneSaysThatItIsRaw() {
        file.writeBytes(picture(1000, 800))
        assertNotNull(preview(StoredPhoto(file, null, kept)))
        assertFalse(kept.exists())
        file.writeBytes(dng(picture(1200, 800)))
        repeat(2) { assertTrue(preview(StoredPhoto(file, null, kept))!!.raw) }
        assertEquals(setOf("preview", "raw"), kept.list()!!.toSet())
    }

    @Test fun aPhotoThatEndedTheAppTwiceStaysAFile() {
        file.writeBytes(picture(3000, 2000))
        kept.mkdirs()
        File(kept, "tries").writeBytes(ByteArray(1))
        assertNotNull(preview(StoredPhoto(file, null, kept)))
        kept.deleteRecursively(); kept.mkdirs()
        File(kept, "tries").writeBytes(ByteArray(2))
        assertNull(preview(StoredPhoto(file, null, kept)))
    }
}
