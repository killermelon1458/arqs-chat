package us.voidpoint.arqs.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.OpenFileProvider
import us.voidpoint.arqs.chat.ui.readVideoPreview
import us.voidpoint.arqs.chat.ui.firstLit
import us.voidpoint.arqs.chat.ui.logic.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideosTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun message(direction: Direction, phase: TransferPhase?, available: Boolean = true, name: String = "a.mp4") =
        Message(
            MessageId(UUID.randomUUID()), direction, name, 1, Instant.EPOCH, null, null, null,
            attachment = Attachment(
                name, "application/octet-stream", 10, available,
                transfer = phase?.let { TransferState(it, 0.5f, null) },
            ),
        )

    @Test
    fun onlyAWholeStoredVideoIsPlayed() {
        assertTrue(canPlay(message(Direction.Incoming, TransferPhase.Done)))
        assertTrue(canPlay(message(Direction.Incoming, null)))
        assertTrue("the sender has the whole file", canPlay(message(Direction.Outgoing, TransferPhase.Active)))
        assertFalse(canPlay(message(Direction.Incoming, TransferPhase.Active)))
        assertFalse(canPlay(message(Direction.Incoming, TransferPhase.Done, available = false)))
        assertFalse(canPlay(message(Direction.Incoming, TransferPhase.Done, name = "a.pdf")))
        assertTrue(isVideo("clip", "video/x-matroska"))
    }

    @Test
    fun audioAndVideoAreToldApart() {
        assertTrue(canPlayAudio(message(Direction.Incoming, TransferPhase.Done, name = "a.MP3")))
        assertFalse(canPlayAudio(message(Direction.Incoming, TransferPhase.Active, name = "a.mp3")))
        assertFalse(canPlayAudio(message(Direction.Incoming, TransferPhase.Done)))
        assertTrue(isAudio("voice.mp4", "audio/mp4"))
        assertFalse(isVideo("voice.mp4", "audio/mp4"))
        assertFalse(isAudio("clip.ogg", "video/ogg"))
    }

    @Test
    fun lengthsAndTroublesAreSaidPlainly() {
        assertEquals("0:05", formatDuration(5_400))
        assertEquals("1:01:01", formatDuration(3_661_000))
        assertNull(videoTrouble(false, false, false))
        assertEquals("This phone cannot play this video's sound.", videoTrouble(false, false, true))
    }

    @Test
    fun aDamagedFileGivesNoPictureAndNoCrash() = runBlocking {
        val file = File.createTempFile("broken", ".mp4").apply { writeText("not a video"); deleteOnExit() }
        assertNull(readVideoPreview(file).frame)
    }

    @Test
    fun aBlackOpeningIsPassedOverForALaterPicture() {
        fun picture(colour: Int) = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }
        val black = picture(Color.BLACK)
        val red = picture(Color.RED)
        val asked = mutableListOf<Long>()
        assertSame(red, firstLit(10_000) { asked += it; if (it < 2_000_000) black else red })
        assertEquals(listOf(-1L, 1_000_000L, 2_500_000L), asked)
        assertNull(firstLit(10_000) { black })
        assertSame(red, firstLit(null) { red })
    }

    @Test
    fun anotherAppReadsOnlyTheGivenStoredFile() {
        val directory = File(context.noBackupFilesDir, "files").apply { mkdirs() }
        val stored = File(directory, "f-${UUID.randomUUID()}").apply { writeText("video") }
        val address = OpenFileProvider.address(context, stored, "a.mp4", "video/mp4")
        assertNotNull(address)
        val provider = Robolectric.buildContentProvider(OpenFileProvider::class.java)
            .create("${context.packageName}.open").get()
        assertEquals("video/mp4", provider.getType(address!!))
        provider.openFile(address, "r").use {
            assertEquals("video", ParcelFileDescriptor.AutoCloseInputStream(it).reader().readText())
        }
        assertThrows(java.io.FileNotFoundException::class.java) { provider.openFile(address, "rw") }
        val outside = address.buildUpon().path("../databases/chat").build()
        assertThrows(java.io.FileNotFoundException::class.java) { provider.openFile(outside, "r") }
        assertNull(OpenFileProvider.address(context, File(context.filesDir, "secret"), "s", "video/mp4"))
    }
}
