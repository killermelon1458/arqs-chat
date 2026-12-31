package us.voidpoint.arqs.chat.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.fake.DemoEngine
import us.voidpoint.arqs.chat.ui.logic.*

/** What the owner's live test of 0.26.0 asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class LiveTestScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val at = Instant.parse("2026-12-29T18:00:00Z")

    private fun contact(name: String) = ContactView(
        ContactId(UUID.nameUUIDFromBytes(name.toByteArray())), ConversationId(UUID.nameUUIDFromBytes("c$name".toByteArray())),
        name, null, null, name.first().lowercase().repeat(64), Trust.Verified, Route.Active, null, false, false,
    )

    private fun message(text: String, attachment: Attachment? = null, written: Instant? = null, outgoing: Boolean = false) = Message(
        MessageId(UUID.randomUUID()), if (outgoing) Direction.Outgoing else Direction.Incoming, text, 1, at, null,
        null, null, attachment = attachment, writtenAt = written,
    )

    // 1. Messages close by themselves

    @Test fun anyMessageClosesByItselfOnceItCanHaveBeenRead() {
        // Not one of the app's texts, so a message added later is covered too.
        val text = "Something nobody has thought of yet went wrong. " + "It takes a while to read. ".repeat(6)
        var closed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { NoticeBar(text, { closed++ }) }
        compose.mainClock.advanceTimeBy(CONFIRMATION_MS + 1_000)
        assertEquals("long texts stay longer", 0, closed)
        compose.mainClock.advanceTimeBy(messageTime(text))
        assertEquals(1, closed)
    }

    @Test fun aShortMessageClosesAfterFiveSecondsAndHasDismiss() {
        var closed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { NoticeBar("File saved.", { closed++ }) }
        compose.mainClock.advanceTimeBy(4_500)
        assertEquals(0, closed)
        compose.mainClock.advanceTimeBy(700)
        assertEquals(1, closed)
        compose.onNodeWithText("Dismiss").performClick()
        assertEquals(2, closed)
    }

    // The selection magnifier of later versions does not run under Robolectric.
    @Config(sdk = [27])
    @Test fun aMessageDoesNotCloseWhileItIsTouched() {
        var closed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { NoticeBar("File saved.", { closed++ }) }
        compose.mainClock.advanceTimeBy(3_000)
        // Beside the words, where holding selects nothing.
        compose.onRoot().performTouchInput { down(androidx.compose.ui.geometry.Offset(24f, centerY)) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(20_000)
        assertEquals(0, closed)
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(4_500)
        assertEquals("the time starts again", 0, closed)
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(1, closed)
    }

    @Config(sdk = [27])
    @Test fun selectingItsTextKeepsAMessageForAWhile() {
        var closed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { NoticeBar("Something to copy.", { closed++ }) }
        compose.onNodeWithText("Something to copy.").performTouchInput { longClick() }
        compose.mainClock.advanceTimeBy(50_000)
        assertEquals(0, closed)
        compose.mainClock.advanceTimeBy(15_000)
        assertEquals("but not for good", 1, closed)
    }

    @Test fun aNoticeWithNothingToDoGoesAwayAndComesBackOnlyWithNewWords() {
        var count by mutableStateOf(1)
        compose.mainClock.autoAdvance = false
        compose.setContent { Column { PassingNotice("test-links", linksLeftText(count)) } }
        compose.onNodeWithText(linksLeftText(1)).assertExists()
        compose.onNodeWithText("Dismiss").assertExists()
        compose.mainClock.advanceTimeBy(messageTime(linksLeftText(1)) + 500)
        compose.onNodeWithText(linksLeftText(1)).assertDoesNotExist()
        compose.runOnUiThread { count = 2 }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText(linksLeftText(2)).assertExists()
    }

    // 2. The pairing code

    @Config(qualifiers = "w1280dp-h750dp-land-xhdpi")
    @Test fun theWholeCodeIsOnTheScreenOfATabletOnItsSide() {
        val model = AppViewModel(DemoEngine())
        compose.setContent { (model.screen as? Screen.Pairing)?.let { PairingScreen(model, it.session) } }
        compose.runOnUiThread { model.startPairing(PairingMode.Combined) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("pairing-qr").fetchSemanticsNodes().isNotEmpty() }
        val code = compose.onNodeWithTag("pairing-qr").getUnclippedBoundsInRoot()
        val screen = compose.onRoot().getBoundsInRoot()
        assertTrue("$code in $screen", code.bottom <= screen.bottom)
        assertTrue("and large", code.bottom - code.top > screen.bottom * 0.7f)
    }

    @Test fun oneCodeIsShownAndASeriesOnRequest() {
        val model = AppViewModel(DemoEngine())
        compose.setContent { (model.screen as? Screen.Pairing)?.let { PairingScreen(model, it.session) } }
        compose.runOnUiThread { model.startPairing(PairingMode.Combined) }
        val note = "The code changes by itself. The other person holds the camera on it until all are read."
        val shown = { compose.onAllNodesWithTag("pairing-qr").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { shown() }
        compose.onNodeWithText(note).assertDoesNotExist()
        compose.onNodeWithText("QR code won\u2019t scan? Try a series of smaller ones").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown() && compose.onAllNodesWithText(note).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Show one large QR code").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown() && compose.onAllNodesWithText(note).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("older", substring = true).assertDoesNotExist()
    }

    @Test fun anUnfinishedPairingIsOnTheChatListAndOpensAgain() {
        val model = AppViewModel(DemoEngine())
        compose.setContent {
            when (val screen = model.screen) {
                is Screen.Pairing -> PairingScreen(model, screen.session)
                else -> ConversationsScreen(model)
            }
        }
        compose.runOnUiThread { model.startPairing(PairingMode.Combined) }
        compose.waitUntil(10_000) { model.screen is Screen.Pairing }
        val opened = model.screen
        compose.runOnUiThread { model.closePairing((opened as Screen.Pairing).session) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("pairing-entry").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("pairing-entry").performClick()
        compose.waitUntil(10_000) { model.screen == opened }
    }

    // 4. Search

    @Test fun searchOpensReadyToType() {
        val model = AppViewModel(ScenarioEngine())
        compose.setContent { SearchScreen(model) }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    // 5. The buttons on the chat list

    private fun list(engine: ScenarioEngine): AppViewModel {
        val model = AppViewModel(engine)
        compose.setContent { if (model.screen == Screen.Conversations) ConversationsScreen(model) }
        return model
    }

    @Test fun plusOffersAContactOrAGroupAndSearchIsBesideIt() {
        val model = list(ScenarioEngine(contacts = listOf(contact("Sam")), groupsAvailable = true))
        compose.onNodeWithText("New contact").assertDoesNotExist()
        val plus = compose.onNodeWithContentDescription("New contact or group")
        val search = compose.onNodeWithContentDescription("Search").getBoundsInRoot()
        assertTrue(search.right < plus.getBoundsInRoot().left)
        assertEquals(search.top, plus.getBoundsInRoot().top)
        plus.performClick()
        compose.onNodeWithText("New contact").assertExists()
        compose.onNodeWithText("New group").performClick()
        compose.waitForIdle()
        assertEquals(Screen.NewGroup(), model.screen)
    }

    @Test fun backAndATapElsewhereCloseTheMenuAndNothingElse() {
        val model = list(ScenarioEngine(contacts = listOf(contact("Sam")), groupsAvailable = true))
        val open = { compose.onNodeWithContentDescription("New contact or group").performClick(); compose.waitForIdle() }
        open()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("New group").assertDoesNotExist()
        open()
        // On the only chat, which must not open.
        val chat = compose.onNodeWithText("Sam", useUnmergedTree = true).getBoundsInRoot()
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(chat.left.toPx() + 4, chat.top.toPx() + 4)) }
        compose.waitForIdle()
        compose.onNodeWithText("New group").assertDoesNotExist()
        assertEquals(Screen.Conversations, model.screen)
    }

    @Test fun withoutGroupsPlusGoesStraightToANewContact() {
        val model = list(ScenarioEngine(contacts = listOf(contact("Sam"))))
        compose.onNodeWithContentDescription("New contact").performClick()
        compose.waitForIdle()
        assertEquals(Screen.NewChat, model.screen)
    }

    @Test fun theLastChatScrollsClearOfTheButtons() {
        list(ScenarioEngine(contacts = (1..30).map { contact("Person $it") }, groupsAvailable = true))
        compose.onNodeWithTag("chats").performScrollToIndex(29).performTouchInput { repeat(3) { swipeUp() } }
        compose.waitForIdle()
        val top = compose.onNodeWithContentDescription("Search").getBoundsInRoot().top
        val rows = compose.onAllNodes(hasClickAction() and hasText("Person", substring = true))
        val lowest = (0 until rows.fetchSemanticsNodes().size).maxOf { rows[it].getBoundsInRoot().bottom.value }
        assertTrue("$lowest above $top", lowest <= top.value)
    }

    // 6. An answered invitation that is not finished

    @Test fun anUnfinishedPairingSaysWhatIsMissing() {
        val view = PairingView(
            SessionId(UUID.randomUUID()), PairingMode.Combined, PairingRole.Responder, PairingStage.Paired, null,
            "0".repeat(64), PairingSource.Camera, null, Route.Pending, false, displayHint = "Sam", awaitingPeer = true,
        )
        assertEquals("Show pairing response again (Sam)", resumeLabel(view))
        assertEquals(
            "Not finished until Sam scans your response and approves it. Keep ARQS Chat open on both phones.",
            unfinishedText(view),
        )
    }

    // 7. A tap on a file

    private val pdf = Attachment("notes.pdf", "application/pdf", 91_000, true)

    @Test fun aTapOpensAFileAndAHoldOpensItsMenu() {
        var opened = 0
        var menus = 0
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                MessageBubble(message(pdf.name, pdf), false, true, {}, {}, {}, { menus++ }, onOpenFile = { opened++ })
            }
        }
        compose.onNodeWithText("notes.pdf").performClick()
        assertEquals(1 to 0, opened to menus)
        compose.onNodeWithText("notes.pdf").performTouchInput { longClick() }
        assertEquals(1 to 1, opened to menus)
    }

    /** An engine that has one file on disk, where the app keeps received ones. */
    private class WithFile(private val stored: File?) : ChatEngine by ScenarioEngine() {
        override suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction) = stored
    }

    private fun tap(attachment: Attachment, stored: File?): Pair<AppViewModel, Int> {
        val model = AppViewModel(WithFile(stored))
        var menus = 0
        lateinit var open: (Message, () -> Unit) -> Unit
        compose.setContent { open = rememberFileOpening(model, ConversationId(UUID.randomUUID())) }
        compose.runOnIdle { open(message(attachment.name, attachment)) { menus++ } }
        compose.waitForIdle()
        return model to menus
    }

    private fun stored() = File(compose.activity.noBackupFilesDir, "files/chunked/obj/r-${UUID.randomUUID()}")
        .apply { parentFile!!.mkdirs(); writeText("data") }

    @Test fun aStoredFileIsHandedToAnotherAppReadOnly() {
        shadowOf(compose.activity.application).checkActivities(false)
        val (model, menus) = tap(pdf.copy(mediaType = "application/octet-stream"), stored())
        val started = shadowOf(compose.activity.application).nextStartedActivity ?: shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertTrue(started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertFalse(started.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertEquals(0, menus)
        assertNull(model.message)
    }

    @Test fun aFileThatNothingOpensShowsItsMenuAndSaysWhy() {
        shadowOf(compose.activity.application).checkActivities(true)
        val (model, menus) = tap(pdf, stored())
        assertEquals(1, menus)
        assertEquals("No app on this device can open that file.", model.message)
    }

    @Test fun anIncompleteFileShowsItsMenu() {
        val (model, menus) = tap(pdf.copy(available = false), null)
        assertEquals(1, menus)
        assertNull(model.message)
    }

    // 9. Both times of a late message

    @Test fun aLateMessageShowsBothTimes() {
        fun lines(message: Message) = messageInfo(message).map { it.substringBefore(":") }
        assertEquals(listOf("Written", "Received"), lines(message("late", written = at.minusSeconds(61))))
        assertEquals(listOf("Received"), lines(message("in time", written = at.minusSeconds(60))))
        assertEquals("a clock that runs ahead", listOf("Received"), lines(message("early", written = at.plusSeconds(600))))
        assertEquals("Sent", lines(message("mine", outgoing = true)).first())
    }
}

