package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.Screen

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h700dp-xhdpi")
class ReactionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun message(text: String, outgoing: Boolean, vararg reactions: Reaction, order: Long = 1) = Message(
        MessageId(UUID.nameUUIDFromBytes(text.toByteArray())), if (outgoing) Direction.Outgoing else Direction.Incoming, text, order,
        Instant.parse("2026-12-30T18:00:00Z"), null, if (outgoing) Evidence.PeerAccepted else null,
        if (outgoing) SendStatus.Settled else null, reactions = reactions.toList(),
    )

    private val sams = Reaction("👍", "Sam", false)
    private val mine = Reaction("😂", "You", true)

    @Test fun theySitBelowTheCornerFacingTheMiddleAndCoverNoText() {
        compose.setContent {
            Column {
                for (outgoing in listOf(true, false)) MessageBubble(
                    message("A text of some length, sent=$outgoing", outgoing, sams, mine), false, true, {}, {}, {}, {},
                )
                MessageBubble(message("ok", false, sams, mine, sams.copy(emoji = "😮"), sams.copy(emoji = "😢")), false, true, {}, {}, {}, {})
            }
        }
        for (outgoing in listOf(true, false)) {
            val text = compose.onNodeWithText("A text of some length, sent=$outgoing", useUnmergedTree = true).getBoundsInRoot()
            val badge = compose.onAllNodesWithContentDescription("Reactions: 👍, 😂")[if (outgoing) 0 else 1].getBoundsInRoot()
            assertTrue("below the text", badge.top >= text.bottom)
            assertTrue("over the edge of the bubble", badge.top < text.bottom + 8.dp)
            if (outgoing) assertTrue(badge.left < text.left + 4.dp && badge.right < text.right)
            else assertTrue(badge.right > text.right - 4.dp && badge.left > text.left)
        }
        val root = compose.onRoot().captureToImage()
        assertTrue(root.width > 0)
        System.getProperty("java.io.tmpdir")
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File("build/reports/screens").apply { mkdirs() }.resolve("reactions.png").outputStream()
            .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun equalOnesAreCountedAndATapShowsWho() {
        var removed = 0
        compose.setContent {
            Surface {
                WithReactions(message("x", true, sams, mine, sams.copy(by = "Kim", emoji = "👍")), { removed++ }) { Box(Modifier.size(100.dp)) }
            }
        }
        compose.onNodeWithContentDescription("Reactions: 👍 2, 😂").performClick()
        for (who in listOf("Sam", "Kim", "You")) compose.onNodeWithText(who).assertIsDisplayed()
        compose.onNodeWithText("Remove yours").performClick()
        assertEquals(1, removed)
        assertEquals(listOf("❤️" to 2), countReactions(listOf(sams.copy(emoji = "❤️"), sams.copy(emoji = "❤"))))
    }

    private class Engine : ChatEngine by ScenarioEngine() {
        val commands = mutableListOf<Command<*>>()
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> submit(command: Command<T>): Admission<T> {
            commands += command
            return Admission.Accepted(Unit) as Admission<T>
        }
    }

    @Test fun theRowOffersTheCommonOnesThenTheLastOther() {
        LastEmoji(compose.activity).value = null
        val engine = Engine()
        val model = AppViewModel(engine)
        val conversation = ConversationId(UUID.randomUUID())
        var shown by mutableStateOf<Message?>(message("a", false))
        var offered by mutableStateOf(true)
        compose.setContent {
            val row = rememberReactionRow(model, conversation, offered)
            shown?.let {
                MessageMenuContent(IntRect(100, 300, 400, 400), false, listOf(MessageAction("Reply") {}), {}, row(it) { shown = null }) {
                    Box(Modifier.size(40.dp).testTag("bubble"))
                }
            }
        }
        COMMON_REACTIONS.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithContentDescription("More emoji").assertIsDisplayed()
        val density = compose.density.density
        assertEquals("the bubble stays where it was", 300f / density, compose.onNodeWithTag("bubble").getBoundsInRoot().top.value, 1f)
        compose.onNodeWithText("👍").performClick()
        compose.waitForIdle()
        assertEquals(Command.React(conversation, message("a", false).id, 1, "👍"), engine.commands.single())

        LastEmoji(compose.activity).used("👍")
        assertEquals("a common one is no other", null, LastEmoji(compose.activity).value)
        LastEmoji(compose.activity).used("🎉")
        shown = message("a", false, mine)
        compose.waitForIdle()
        compose.onNodeWithText("🎉").assertExists()
        compose.onNodeWithText("😂").performClick()
        compose.waitForIdle()
        assertEquals("the same again takes it back", null, (engine.commands.last() as Command.React).emoji)
        offered = false
        shown = message("a", false)
        compose.waitForIdle()
        compose.onNodeWithText("👍").assertDoesNotExist()
        compose.onNodeWithText("Reply").assertIsDisplayed()
    }
}
