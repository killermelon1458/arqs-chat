package us.voidpoint.arqs.chat.ui

import android.Manifest
import android.media.MediaMetadataRetriever
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import us.voidpoint.arqs.chat.contract.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h700dp-xhdpi")
class VoiceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Engine : ChatEngine by ScenarioEngine() {
        override suspend fun fileAllowance(id: ConversationId, name: String, mediaType: String) =
            Admission.Accepted(FileAllowance(10_000_000, FileLimitCause.entries.first()))
    }

    private val chat = ConversationId(UUID.randomUUID())
    private val model = AppViewModel(Engine())
    private var open by mutableStateOf(true)
    private val recorder get() = VoiceRecorder.of(compose.activity)
    private val waiting get() = model.attachments[chat].orEmpty()

    @Before fun allow() = shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)

    @After fun end() = recorder.discard()

    private fun show() = compose.setContent {
        if (open) ComposerBar(
            "", null, true, {}, {}, {}, canAttach = true, waiting = waiting, onRemove = { model.removeAttachment(chat, it) },
            voice = rememberVoice(model, chat, enabled = true),
        )
    }

    /** The model works on the main looper, which has to run meanwhile. */
    private fun until(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        condition()
    }

    /** A recording under way, which will be readable with this length; null leaves it unreadable. */
    private fun record(ms: Long? = 4_000): File {
        compose.onNodeWithContentDescription("Record a voice message").performClick()
        until { recorder.current != null }
        val file = recorder.current!!.file
        file.writeText("sound")
        readable(file, ms)
        return file
    }

    private fun readable(file: File, ms: Long?) {
        if (ms != null) ShadowMediaMetadataRetriever.addMetadata(
            DataSource.toDataSource(file.path), MediaMetadataRetriever.METADATA_KEY_DURATION, "$ms",
        )
    }

    @Test fun theMicrophoneIsThereOnlyWhileTheBoxIsEmpty() {
        var text by mutableStateOf("")
        var canAttach by mutableStateOf(true)
        var since by mutableStateOf<Long?>(null)
        var stopped = 0
        compose.setContent {
            Column { ComposerBar(text, null, text != "", {}, {}, {}, canAttach = canAttach, voice = VoiceControls(since, {}, { stopped++ }, {})) }
        }
        compose.onNodeWithContentDescription("Record a voice message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        text = "hi"
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.onNodeWithContentDescription("Record a voice message").assertDoesNotExist()
        text = ""
        canAttach = false
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        canAttach = true
        since = android.os.SystemClock.elapsedRealtime()
        compose.onNodeWithContentDescription("Delete recording").assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop recording").performClick()
        assertEquals(1, stopped)
    }

    @Test fun aRecordingWaitsInTheBoxAndCanBeHeardDeletedOrSent() {
        show()
        val file = record()
        compose.runOnUiThread { recorder.stop() }
        until { waiting.isNotEmpty() }
        val item = waiting.single()
        assertEquals(listOf(VOICE_NAME, VOICE_TYPE, file), listOf(item.name, item.mediaType, item.source))
        assertTrue(item.ready)
        compose.onNodeWithText("Voice message, 0:04").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play recording").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.onNodeWithContentDescription("Delete recording").performClick()
        compose.waitForIdle()
        assertTrue(waiting.isEmpty())
        assertFalse(file.exists())
        compose.onNodeWithContentDescription("Record a voice message").assertIsDisplayed()
    }

    @Test fun leavingTheAppOrTheChatEndsAndKeepsIt() {
        show()
        record()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull(recorder.current)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        until { waiting.size == 1 }
        compose.runOnUiThread { model.removeAttachment(chat, waiting.single().id) }
        compose.waitForIdle()
        record()
        open = false
        compose.waitForIdle()
        assertNull(recorder.current)
        until { waiting.size == 1 }
    }

    @Test fun nothingIsKeptOfOneDeletedOrTooShort() {
        show()
        val first = record()
        compose.runOnUiThread { recorder.discard() }
        compose.waitForIdle()
        assertFalse(first.exists())
        val second = record(ms = null)
        compose.runOnUiThread { recorder.stop() }
        until { model.message != null }
        assertEquals("That recording was too short.", model.message)
        assertTrue(waiting.isEmpty())
        assertFalse(second.exists())
    }

    @Test fun oneThatWasNotSentIsThereAgainAfterTheAppEnded() {
        val files = VoiceFiles(compose.activity)
        val id = UUID.randomUUID()
        val whole = files.create(chat, id).apply { writeText("sound") }
        readable(whole, 61_000)
        val broken = files.create(chat, UUID.randomUUID()).apply { writeText("half") }
        val other = files.create(ConversationId(UUID.randomUUID()), UUID.randomUUID()).apply { writeText("other") }
        show()
        until { waiting.isNotEmpty() }
        compose.waitForIdle()
        assertEquals("sent under the same ID", id, waiting.single().id)
        compose.onNodeWithText("Voice message, 1:01").assertIsDisplayed()
        until { !broken.exists() }

        files.forget("${chat.value}/12/")
        assertTrue("one message", whole.exists())
        files.forget("${chat.value}/")
        assertFalse(whole.exists())
        assertTrue(other.exists())
        files.forget("")
        assertFalse(other.exists())
    }

    @Test fun aRefusalOfTheMicrophoneIsExplainedAndABuildWithoutItHasNone() {
        shadowOf(compose.activity.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        var controls: VoiceControls? = null
        compose.setContent {
            assertNull(rememberVoice(model, chat, enabled = false))
            controls = rememberVoice(model, chat, enabled = true)
        }
        assertNotNull(controls)
        compose.runOnUiThread { controls!!.onStart() }
        val asked = shadowOf(compose.activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), asked.requestedPermissions.toList())
        assertNull(recorder.current)
        compose.runOnUiThread {
            compose.activity.onRequestPermissionsResult(
                asked.requestCode, asked.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
            )
        }
        compose.waitForIdle()
        assertTrue(model.message!!.contains("may not use the microphone"))
    }
}
