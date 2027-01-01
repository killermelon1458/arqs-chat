package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.FileAllowance
import us.voidpoint.arqs.chat.contract.FileLimitCause

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachTest {
    private val context = RuntimeEnvironment.getApplication()
    private val outgoing = File(context.cacheDir, "outgoing")
    private val jpeg = ByteArrayOutputStream().also {
        Bitmap.createBitmap(900, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(Bitmap.CompressFormat.JPEG, 90, it)
    }.toByteArray().let { it.copyOf(2) + byteArrayOf(-1, 0xfe.toByte(), 0, 12) + "SECRETGPS!".toByteArray() + it.copyOfRange(2, it.size) }

    private fun prepare(bytes: ByteArray, name: String, type: String, limit: Long = 1 shl 30, piped: Boolean = false) = runBlocking {
        val uri = if (piped) Uri.parse("content://pipe/$name").also { shadowOf(context.contentResolver).registerInputStream(it, bytes.inputStream()) }
        else Uri.fromFile(File(context.cacheDir, name).apply { writeBytes(bytes) })
        preparePhoto(context, UUID.randomUUID(), uri, name, type) { _, _ -> FileAllowance(limit, FileLimitCause.PacketLimit) }!!
    }

    private fun PendingAttachment.content() = bytes ?: source!!.readBytes()

    @Test fun aPhotoLosesItsLocationFromAFileAndFromAPipe() {
        for (piped in listOf(false, true)) {
            val large = jpeg + ByteArray(200_000) { 7 } // what stands after the picture is dropped
            val done = prepare(large, "a$piped.jpg", "image/jpeg", piped = piped)
            assertNull(done.error)
            assertTrue(done.ready)
            assertFalse("SECRETGPS" in String(done.content(), Charsets.ISO_8859_1))
            assertEquals(jpeg.size - 14, done.content().size)
            assertTrue("no copy with the location stays", outgoing.listFiles().orEmpty().none { it.name.endsWith(".in") })
        }
    }

    @Test fun oneThatCannotBeCleanedAsksFirst() {
        val damaged = jpeg.copyOf(jpeg.size - 40)
        val asking = prepare(damaged, "b.jpg", "image/jpeg")
        assertEquals(LocationLeft.Possible, asking.location)
        assertTrue(asking.prepared)
        assertFalse("not before the user agreed", asking.ready)
        val agreed = asking.withLocation()
        assertTrue(agreed.ready)
        assertArrayEquals(damaged, agreed.content())
        assertEquals(LocationLeft.Possible, prepare("FUJIFILMCCD-RAW".toByteArray() + ByteArray(50), "c.raf", "image/x-fuji-raf").location)
    }

    @Test fun oneWithoutALocationGoesAsAFile() {
        // The smallest TIFF: one directory with one entry.
        val tiff = "II*\u0000".toByteArray() + byteArrayOf(8, 0, 0, 0, 1, 0, 0, 1, 3, 0, 1, 0, 0, 0, 5, 0, 0, 0, 0, 0, 0, 0)
        for ((name, type) in listOf("d.tif" to "image/tiff", "e.bmp" to "image/bmp")) prepare(tiff, name, type).let {
            assertNull(it.location)
            assertTrue(it.ready)
            assertArrayEquals(tiff, it.content())
        }
    }

    @Test fun oneThatIsTooLargeLeavesNothingBehind() {
        for (piped in listOf(false, true)) assertNotNull(prepare(jpeg, "f$piped.jpg", "image/jpeg", limit = 1000, piped = piped).error)
        assertEquals(emptyList<File>(), outgoing.listFiles().orEmpty().toList())
    }
}
