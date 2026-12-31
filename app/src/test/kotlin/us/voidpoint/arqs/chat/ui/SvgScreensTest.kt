package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.svg.Svg
import us.voidpoint.arqs.chat.svg.SvgAsk
import us.voidpoint.arqs.chat.svg.SvgDrawing
import us.voidpoint.arqs.chat.svg.SvgPart
import us.voidpoint.arqs.chat.svg.SvgSamples
import us.voidpoint.arqs.chat.ui.logic.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class SvgScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val before = Svg.drawer
    @After fun restore() { Svg.drawer = before }

    @Test fun aDrawingIsAPictureOnlyInBuildsThatShowThem() = runBlocking {
        Svg.drawer = null
        assertNull(decodeImage(SvgSamples.plain, 1024))
        val asked = mutableListOf<SvgAsk>()
        Svg.drawer = { bytes, ask -> asked += ask; SvgDrawing.draw(bytes, ask) }
        assertNotNull(decodeImage(SvgSamples.plain, 1024))
        assertNotNull(decodeImage(SvgSamples.plain, 4096))
        assertNull("shown as an ordinary file", decodeImage(SvgSamples.entities, 1024))
        assertNull("never handed over", decodeImage("no drawing".toByteArray(), 1024))
        assertEquals(listOf(1024, 2048, 1024), asked.map { it.maxSide })
    }

    @Test fun inAGroupADrawingIsAPictureAndARefusedOneAFile() {
        Svg.drawer = { bytes, ask -> SvgDrawing.draw(bytes, ask) }
        val id = ConversationId(UUID.randomUUID())
        val at = Instant.parse("2026-12-30T18:00:00Z")
        val sam = "s".repeat(64)
        fun member(name: String, self: Boolean) = GroupMemberView(
            name.first().lowercase().repeat(64), null, name, null, self, !self, GroupAnswer.Accepted, GroupRequirement.Ready, false,
        )
        fun file(name: String, order: Long) = Message(
            MessageId(UUID.randomUUID()), Direction.Incoming, name, order, at, null, null, null,
            sender = sam, attachment = Attachment(name, "image/svg+xml", 500, true),
        )
        val files = mapOf(file("plan.svg", 1) to SvgSamples.plain, file("harmful.svg", 2) to SvgSamples.entities)
        val scenario = ScenarioEngine(
            initialMessages = mapOf(id to files.keys.toList()),
            groups = listOf(GroupView(id, "Trip", null, GroupState.Active, false, listOf(member("Me", true), member("Sam", false)),
                null, false, false, 0, canSend = true, updatedAt = at)),
        )
        val engine = object : ChatEngine by scenario {
            override suspend fun fileBytes(conversation: ConversationId, message: MessageId, direction: Direction) =
                files.entries.find { it.key.id == message }?.value
        }
        val model = AppViewModel(engine)
        model.navigate(Screen.Group(id))
        compose.setContent { (model.screen as? Screen.Group)?.let { GroupScreen(model, it) } }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Received photo").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("harmful.svg").assertExists()
        compose.onNodeWithText("plan.svg").assertDoesNotExist()
    }

    @Test fun enlargingAsksForThePartThatIsSeenAndOffersAnotherApp() {
        val asked = mutableListOf<SvgPart>()
        var elsewhere = 0
        val photo = SvgDrawing.draw(SvgSamples.plain, SvgAsk(800))!!.asImageBitmap()
        compose.setContent {
            MaterialTheme {
                PhotoViewerContent(
                    photo, "plan.svg", 100, true, {}, PhotoActions({}, {}, {}, {}, { elsewhere++ }), {},
                    { part -> asked += part; SvgDrawing.draw(SvgSamples.plain, SvgAsk(0, part))?.asImageBitmap() },
                )
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("not enlarged, so nothing more is drawn", asked.isEmpty())
        compose.onNodeWithTag("photo").performTouchInput { doubleClick() }
        // The tap is seen, then the short pause passes.
        repeat(3) { compose.waitForIdle(); compose.mainClock.advanceTimeBy(500) }
        // Three times as large, in the middle: a third of the width and all of the height, on the window's pixels.
        val part = asked.last()
        assertEquals(1f / 3, part.right - part.left, .01f)
        assertEquals(0f, part.top, .001f)
        assertEquals(800, part.width)
        compose.onNodeWithText("Open in another app").performClick()
        assertEquals(1, elsewhere)
    }
}
