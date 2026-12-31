package us.voidpoint.arqs.chat

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.ui.logic.Clip

/** The player on a real Android, with a generated tone. No account, contact or server is used. */
@RunWith(AndroidJUnit4::class)
class PlaybackDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val playback = Playback.of(context)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val wasInBackground = playback.background

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { String(it.readBytes()) }

    private fun await(what: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20_000
        while (!onMain(check)) {
            assertTrue("timed out: $what", SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(100)
        }
    }

    private fun tone(seconds: Int): File {
        val rate = 8_000
        val data = rate * 2 * seconds
        val bytes = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(data)
        repeat(rate * seconds) { bytes.putShort(if (it % 32 < 16) 2000 else -2000) }
        return File(context.cacheDir, "tone$seconds.wav").apply { writeBytes(bytes.array()) }
    }

    private fun clip(order: Long) = Clip(
        ConversationId(UUID(1, 1)), MessageId(UUID(2, order)), Direction.Incoming, order, "tone.wav", "Test", false,
    )

    private fun open() {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        SystemClock.sleep(2_000)
    }

    private fun home() {
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        SystemClock.sleep(2_000)
    }

    private fun notice() = manager.activeNotifications.find { it.id == PlaybackService.NOTIFICATION }?.notification

    @After
    fun clean() {
        onMain {
            playback.keepInBackground(wasInBackground)
            playback.forget("")
        }
    }

    @Test
    fun leavingStopsAndThePlaceIsKept() {
        val long = tone(60)
        open()
        onMain {
            playback.keepInBackground(false)
            playback.forget("")
            playback.load(clip(1), long, true)
        }
        await("plays") { playback.view.playing && playback.view.position > 2_000 }
        assertTrue("no notification with the setting off", notice() == null)
        home()
        await("stopped on leaving") { playback.current == null }
        val kept = playback.positions.at(clip(1).key)
        assertTrue("kept $kept", kept > 2_000)
        open()
        onMain { playback.load(clip(1), long, false) }
        await("loaded") { playback.view.duration > 0 }
        assertEquals(kept, onMain { playback.view.position })
    }

    @Test
    fun aFinishedClipStartsAgainAndOnlyOnePlays() {
        val short = tone(3)
        open()
        onMain { playback.load(clip(2), tone(60), true) }
        await("plays") { playback.view.playing }
        onMain { playback.load(clip(3), short, true) }
        await("the other one plays") { playback.current == clip(3) && playback.view.position > 1_200 }
        await("finishes") { !playback.view.wanted }
        assertEquals(0, playback.positions.at(clip(3).key))
        onMain { playback.play() }
        await("plays from the start") { playback.view.playing && playback.view.position < 2_000 }
    }

    /** Removing the app's task is what swiping it out of the recent apps does. */
    private fun swipeAway() = onMain {
        context.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
    }

    @Test
    fun swipingTheAppAwayStopsPlayback() {
        val long = tone(120)
        for ((order, paused) in listOf(5L to false, 6L to true)) {
            open()
            onMain {
                playback.keepInBackground(true)
                playback.load(clip(order), long, true)
            }
            await("plays") { playback.view.playing && playback.view.position > 2_000 }
            await("notification") { notice() != null }
            if (paused) {
                onMain { playback.toggle() }
                await("paused") { !playback.view.wanted }
            }
            home()
            swipeAway()
            await("stopped, paused=$paused") { playback.current == null }
            await("notification gone") { notice() == null }
            assertTrue(playback.positions.at(clip(order).key) > 2_000)
        }
    }

    @Test
    fun inTheBackgroundWithControls() {
        val long = tone(120)
        open()
        onMain {
            playback.keepInBackground(true)
            playback.load(clip(4), long, true)
        }
        await("plays") { playback.view.playing }
        await("notification") { notice() != null }
        fun title() = notice()?.extras?.getCharSequence("android.title")?.toString()
        // Previews are on in a new installation; turning them off takes the name out at once.
        assertEquals("tone.wav", title())
        onMain { playback.showNames = false }
        await("name hidden") { title() == "ARQS Chat" }
        val outside = shell("dumpsys media_session")
        assertTrue(outside, "tone.wav" !in outside)
        home()
        val before = onMain { playback.view.position }
        SystemClock.sleep(5_000)
        assertTrue("goes on in the background", onMain { playback.view.playing && playback.view.position > before + 3_000 })
        val foreground = shell("dumpsys activity services ${context.packageName}")
        assertTrue(foreground, "isForeground=true" in foreground)

        // A headset button.
        shell("input keyevent KEYCODE_MEDIA_PLAY_PAUSE")
        await("button pauses") { !playback.view.wanted }
        shell("input keyevent KEYCODE_HEADSETHOOK")
        await("button plays") { playback.view.playing }

        // The notification's own buttons.
        // The notification is redrawn a moment after the player changes.
        await("offers pause") { notice()?.actions?.any { it.title == "Pause" } == true }
        notice()!!.actions.first { it.title == "Pause" }.actionIntent.send()
        await("notification pauses") { !playback.view.wanted }
        await("offers play") { notice()?.actions?.any { it.title == "Play" } == true }
        notice()!!.actions.first { it.title == "Play" }.actionIntent.send()
        await("notification plays") { playback.view.playing }

        shell("input keyevent KEYCODE_SLEEP")
        val asleep = onMain { playback.view.position }
        SystemClock.sleep(5_000)
        val advanced = onMain { playback.view.position } - asleep
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        assertTrue("goes on with the screen off: $advanced", advanced > 3_000)

        // What a call does: another owner takes the sound for a while, then gives it back.
        val audio = context.getSystemService(AudioManager::class.java)
        val call = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
            .setOnAudioFocusChangeListener {}.build()
        audio.requestAudioFocus(call)
        await("pauses for a call") { !playback.view.wanted }
        audio.abandonAudioFocusRequest(call)
        SystemClock.sleep(1_500)
        assertTrue("stays paused after it", onMain { !playback.view.wanted })

        // What swiping the notification away does.
        notice()!!.deleteIntent.send()
        await("removing stops") { playback.current == null }
        await("notification gone") { notice() == null }
        assertTrue(playback.positions.at(clip(4).key) > 5_000)
    }
}
