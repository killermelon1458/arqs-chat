package us.voidpoint.arqs.chat.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.fake.DemoEngine

/** The viewer's hold on the shared player. The player runs without a real picture here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun openingPlaysClosingStopsAndAStoppedVideoDoesNotRestart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // A second of silence: the player goes by the content, not the name.
        val wave = ByteBuffer.allocate(44 + 16_000).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + 16_000).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(16_000)
        val file = File(context.cacheDir, "a.mp4").apply { writeBytes(wave.array()) }
        val demo = DemoEngine()
        val model = AppViewModel(object : ChatEngine by demo {
            override suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction) = file
        })
        val playback = Playback.of(context)
        val message = Message(
            MessageId(UUID.randomUUID()), Direction.Incoming, "a.mp4", 3, Instant.EPOCH, null, null, null,
            attachment = Attachment("a.mp4", "video/mp4", 64, true),
        )
        val chat = ConversationId(UUID.randomUUID())
        var open by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (open) {
                    VideoViewer(
                        model, chat, message, PhotoActions({}, {}, {}, {}),
                    ) { open = false }
                }
            }
        }
        compose.waitUntil { playback.current != null }
        assertEquals(message.id, playback.current?.message)

        compose.waitForIdle()
        assertTrue("the first opening plays", playback.view.wanted)
        // What Close in the notification does.
        compose.runOnUiThread { playback.stop() }
        compose.waitForIdle()
        compose.waitUntil { playback.current != null }
        compose.waitForIdle()
        assertFalse("it is loaded again, paused", playback.view.wanted)

        compose.runOnUiThread { open = false }
        compose.waitForIdle()
        assertNull(playback.current)
        assertTrue(!playback.view.wanted)
    }
}
