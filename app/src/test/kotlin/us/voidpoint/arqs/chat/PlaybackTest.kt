package us.voidpoint.arqs.chat

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val playback = Playback.of(context)
    private val chat = ConversationId(UUID.randomUUID())
    private val file by lazy { File(context.cacheDir, "clip.mp3").apply { writeBytes(ByteArray(64)) } }

    private fun clip(order: Long = 7, video: Boolean = false, conversation: ConversationId = chat) =
        Clip(conversation, MessageId(UUID.randomUUID()), Direction.Incoming, order, "song.mp3", "Ana", video)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Before
    fun clean() {
        playback.keepInBackground(false)
        playback.forget("")
        playback.showNames = false
    }

    @After
    fun stop() = playback.stop()

    @Test
    fun aPlaceIsKeptUntilTheClipFinishesOrIsDeleted() {
        val one = clip(1)
        val two = clip(2)
        playback.positions.keep(one.key, 30_000, 60_000)
        playback.positions.keep(two.key, 30_000, 0)
        val reopened = Positions(context.getSharedPreferences("arqs-chat-playback", Context.MODE_PRIVATE))
        assertEquals(30_000, reopened.at(one.key))
        playback.positions.keep(one.key, 59_800, 60_000)
        assertEquals("a finished clip starts again", 0, playback.positions.at(one.key))
        playback.forget(requireNotNull(deletedClips(Command.ConfirmDelete(chat, two.message, two.order)) { null }))
        assertEquals(0, playback.positions.at(two.key))
    }

    @Test
    fun aDeletionNamesOnlyWhatItRemoves() {
        val contact = ContactId(UUID.randomUUID())
        val kept = clip(12)
        val gone = clip(1)
        val elsewhere = clip(1, conversation = ConversationId(UUID.randomUUID()))
        listOf(kept, gone, elsewhere).forEach { playback.positions.keep(it.key, 5_000, 0) }
        playback.forget(requireNotNull(deletedClips(Command.ConfirmDelete(chat, gone.message, 1)) { null }))
        assertEquals("order 1 is not order 12", 5_000, playback.positions.at(kept.key))
        assertEquals(0, playback.positions.at(gone.key))
        assertNull(deletedClips(Command.ConfirmRemove(contact, deleteHistory = false)) { chat })
        playback.forget(requireNotNull(deletedClips(Command.ConfirmRemove(contact, deleteHistory = true)) { chat }))
        assertEquals(0, playback.positions.at(kept.key))
        assertEquals(5_000, playback.positions.at(elsewhere.key))
        assertEquals("", deletedClips(Command.ConfirmReset) { null })
    }

    @Test
    fun oneClipAtATimeFromWhereItWasLeft() {
        val first = clip(1)
        val second = clip(2)
        playback.positions.keep(second.key, 20_000, 0)
        playback.load(first, file, play = true)
        val old = playback.player
        assertTrue(playback.view.wanted)
        playback.load(second, file, play = false)
        assertEquals(second, playback.current)
        assertTrue("the first player is gone", old !== playback.player)
        assertEquals(20_000, requireNotNull(playback.player).currentPosition)
        assertFalse(playback.view.wanted)
        playback.startOver()
        assertEquals(0, playback.positions.at(second.key))
    }

    @Test
    fun withTheSettingOffLeavingStopsAndNothingIsShownOutside() {
        val audio = clip(1)
        playback.load(audio, file, play = true)
        idle()
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
        playback.left(chat)
        assertNull(playback.current)
        playback.load(audio, file, play = true)
        playback.appHidden()
        assertNull(playback.current)
    }

    @Test
    fun withTheSettingOnItGoesOnWithANotificationThatHidesNames() {
        playback.keepInBackground(true)
        val audio = clip(1)
        playback.load(audio, file, play = true)
        val start = requireNotNull(shadowOf(context as android.app.Application).nextStartedService)
        assertEquals(PlaybackService::class.java.name, start.component?.className)
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.onStartCommand(start, 0, 1)
        playback.left(chat)
        playback.appHidden()
        assertEquals(audio, playback.current)

        val manager = context.getSystemService(NotificationManager::class.java)
        fun title() = shadowOf(manager).getNotification(PlaybackService.NOTIFICATION)
            ?.extras?.getCharSequence("android.title")?.toString()
        assertEquals("ARQS Chat", title())
        playback.showNames = true
        playback.pause()
        idle()
        assertEquals("song.mp3", title())

        // Swiping the notification away sends this.
        service.onStartCommand(android.content.Intent().setAction(PlaybackService.CLOSE), 0, 2)
        assertNull(playback.current)
        assertNull(title())
        service.onDestroy()
    }

    @Test
    fun turningTheSettingOffStops() {
        playback.keepInBackground(true)
        playback.load(clip(1), file, play = true)
        assertNotNull(playback.current)
        playback.keepInBackground(false)
        assertNull(playback.current)
    }
}
