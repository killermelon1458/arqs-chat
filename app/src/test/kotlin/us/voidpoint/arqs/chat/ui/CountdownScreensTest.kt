package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class CountdownScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-12-31T18:00:00Z")
    private var shown by mutableStateOf<Countdown?>(null)
    private var width by mutableStateOf(360.dp)
    private var font by mutableStateOf(1f)

    private fun left(seconds: Long, atMost: Boolean = false) = countdown(now.plusSeconds(seconds), now, atMost)

    /** Every title with every length of the countdown: whole, inside the page, and never over the title. */
    @Test fun itStandsBesideTheTitleOrBelowItAndIsNeverCutOff() {
        var title by mutableStateOf("")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, font)) {
                Box(Modifier.width(width).testTag("page")) { TimedHeading(title, shown) }
            }
        }
        val beside = mutableMapOf<String, Boolean>()
        for (name in listOf("Step 1 of 2 · Invitation", "Step 2 of 2 · Response", "Review before approving", "Your code")) {
            for (size in listOf(320.dp, 240.dp)) for (scale in listOf(1f, 1.3f, 2f)) {
                for ((kind, value) in listOf("time" to left(566), "at most" to left(566, atMost = true), "last" to left(30))) {
                    title = name; width = size; font = scale; shown = value
                    compose.waitForIdle()
                    val page = compose.onNodeWithTag("page").getUnclippedBoundsInRoot()
                    val head = compose.onNodeWithText(name).getUnclippedBoundsInRoot()
                    val time = compose.onNodeWithTag("countdown").getUnclippedBoundsInRoot()
                    val case = "$name, $size, $scale, $kind: $head $time in $page"
                    assertTrue(case, time.left >= page.left && time.right <= page.right && time.bottom <= page.bottom)
                    assertTrue(case, time.left >= head.right || time.top >= head.bottom)
                    if (size == 320.dp && scale == 1f) beside["$name, $kind"] = time.left >= head.right
                }
            }
        }
        println("on one line at 320 dp: $beside")
        assertTrue(beside.filterKeys { it.endsWith("time") }.values.all { it })
    }

    @Test fun itIsReadByAScreenReaderButNeverAnnounced() {
        shown = left(566)
        compose.setContent { TimedHeading("Your code", shown) }
        val node = compose.onNodeWithTag("countdown").assertContentDescriptionEquals("Expires in 9 minutes").fetchSemanticsNode()
        assertFalse(SemanticsProperties.LiveRegion in node.config)
        shown = left(565)
        compose.onNodeWithTag("countdown").assertContentDescriptionEquals("Expires in 9 minutes")
        shown = null
        compose.onNodeWithTag("countdown").assertDoesNotExist()
        compose.onNodeWithText("Your code").assertIsDisplayed()
    }

    private val view = PairingView(
        SessionId(UUID(0, 1)), PairingMode.Combined, PairingRole.Responder, PairingStage.Review, now.plusSeconds(600),
        "a".repeat(64), PairingSource.Camera, ReviewHandle(UUID(0, 2)), Route.Missing, false, displayHint = "Sam",
    )

    @Test fun theReviewStaysUsableWhenTheTimeIsProbablyOver() {
        var approved = 0
        compose.setContent {
            PairingReview(view, false, { approved++ }, {}, countdown = countdown(view.copy(statedEnd = now), now), probablyOver = true)
        }
        compose.onNodeWithTag("countdown").assertContentDescriptionEquals("The time is probably over")
        compose.onNodeWithText(PROBABLY_OVER).assertIsDisplayed()
        compose.onNodeWithText("I trust this fingerprint").assertIsEnabled().performClick()
        assertEquals(1, approved)
    }

    @Test fun theChatListRowShowsItToo() {
        var opened = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 2f)) {
                PairingEntryRow(pairingEntry(view, now.plusSeconds(30))!!, { opened++ }, {})
            }
        }
        compose.onNodeWithTag("pairing-entry").assert(hasText("Pairing with Sam")).assert(hasContentDescription("Expires in at most 9 minutes")).performClick()
        assertEquals(1, opened)
    }

    /** The whole screen: from the review to the page for the time that ran out. */
    @Test fun thePageForTheTimeThatRanOutTakesOverFromTheReview() {
        val engine = ScenarioEngine()
        val open = view.copy(expiresAt = Instant.now().plusSeconds(3))
        engine.setPairing(open)
        val model = AppViewModel(engine)
        compose.setContent { PairingScreen(model, open.id) }
        compose.onNodeWithText("Review before approving").assertExists()
        compose.waitUntil(15_000) {
            Thread.sleep(200)
            compose.mainClock.advanceTimeBy(1_100)
            compose.onAllNodesWithText("The time ran out").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("I trust this fingerprint").assertDoesNotExist()
        compose.onNodeWithText("Scan a new invitation").assertExists()
    }
}
