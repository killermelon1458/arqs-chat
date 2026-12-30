package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import us.voidpoint.arqs.chat.ChatApplication
import us.voidpoint.arqs.chat.MainActivity
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.*

/**
 * The status bar over a playing video whose controls are hidden. The host puts any video into the app's
 * files as `clip.mp4`; without it this does nothing. The top of the screen is black while the bar is hidden.
 */
class ViewerBarsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { String(it.readBytes()) }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Bright points in the strip where the clock and the icons are. */
    private fun bar(): Int {
        val screen = instrumentation.uiAutomation.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false)
        val height = (20 * context.resources.displayMetrics.density).toInt()
        val row = IntArray(screen.width * height)
        screen.getPixels(row, 0, screen.width, 0, 0, screen.width, height)
        return row.count { (it shr 8 and 255) > 128 }
    }

    @Test fun aSwipeShowsTheStatusBarWhileAVideoPlays() {
        val clip = File(context.filesDir, "clip.mp4")
        assumeTrue(clip.isFile)
        val real = (context.applicationContext as ChatApplication).engine
        val model = AppViewModel(object : ChatEngine by real {
            override suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction) = clip
        })
        val message = Message(
            MessageId(UUID.randomUUID()), Direction.Incoming, "clip.mp4", 3, Instant.EPOCH, null, null, null,
            attachment = Attachment("clip.mp4", "video/mp4", clip.length(), true),
        )
        val chat = ConversationId(UUID.randomUUID())
        var open by mutableStateOf(false)
        // The app's own activity, since a compose test rule runs effects on a clock of its own.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(2_000)
        val activity = onMain {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
        }
        onMain { activity.setContent {
            if (open) VideoViewer(model, chat, message, PhotoActions({}, {}, {}, {})) { open = false }
        } }
        val size = android.graphics.Point().also {
            @Suppress("DEPRECATION") (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(it)
        }
        // Touched first, as a person does to open a video. A test starts as if a keyboard were in use, and
        // older Android then gives a control the focus, which rightly keeps the controls up.
        SystemClock.sleep(1_000)
        shell("input tap ${size.x / 2} ${size.y / 2}")
        SystemClock.sleep(500)
        onMain { open = true }
        val playback = onMain { Playback.of(context) } // the app makes its one player on the main thread
        val end = SystemClock.elapsedRealtime() + 15_000
        while (!onMain { playback.view.playing }) {
            if (SystemClock.elapsedRealtime() > end) {
                val state = onMain { "${activity.lifecycle.currentState} clip=${playback.current != null} wanted=${playback.view.wanted} failed=${playback.view.failed} state=${playback.player?.playbackState}" }
                throw AssertionError("does not play: $state " + Regex("mCurrentFocus=.*").findAll(shell("dumpsys window")).joinToString { it.value })
            }
            SystemClock.sleep(100)
        }
        SystemClock.sleep(7_000) // the controls hide after five
        val hidden = bar()
        val swipe = "input swipe ${size.x / 2} 1 ${size.x / 2} ${size.y / 3} 250"
        shell(swipe)
        val seen = (1..4).map { SystemClock.sleep(350); bar() }
        shell(swipe)
        SystemClock.sleep(1_200)
        val focus = Regex("mCurrentFocus=.*").findAll(shell("dumpsys window")).joinToString { it.value }
        val shade = "StatusBar" in focus || "NotificationShade" in focus
        val playing = onMain { playback.view.playing }
        shell("cmd statusbar collapse"); shell("service call statusbar 2")
        val report = "hidden=$hidden after swipe=$seen after second swipe=$shade playing=$playing"
        instrumentation.sendStatus(0, android.os.Bundle().apply { putString("lab", report) })
        onMain { open = false; activity.finish() }
        assertTrue("hidden at first: $report", hidden < 20)
        assertTrue("stays after the swipe: $report", seen.all { it > hidden + 50 })
        assertTrue(report, playing)
        assertTrue("the shade opens: $report $focus", shade)
    }
}
