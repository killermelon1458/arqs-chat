package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.LinkFix
import us.voidpoint.arqs.chat.contract.LinkFixResult
import us.voidpoint.arqs.chat.ui.logic.codeTimeLeft

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class FixLinkScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-12-30T18:00:00Z")
    private var fix by mutableStateOf<LinkFix?>(null)
    private val done = mutableListOf<String>()

    private fun state(code: String? = null, left: Long = 600, checking: Boolean = false, result: LinkFixResult? = null) =
        LinkFix(ContactId(UUID(0, 1)), code, code?.let { now.plusSeconds(left) }, checking, result)

    private fun show() = compose.setContent {
        Column {
            FixLinkContent(
                "Ada", fix, now, false, { done += "get" }, { done += "enter $it" }, { done += "cancel" }, { done += "done" },
            )
        }
    }

    @Test fun onePersonGetsACodeAndSeesItsTime() {
        show()
        compose.onNodeWithText("Get a code").performClick()
        fix = state("ABC123", left = 540)
        compose.onNodeWithText("ABC123").assertIsDisplayed()
        compose.onNodeWithText("9 minutes left", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Copy code").assertIsDisplayed()
        compose.onNodeWithText("Stop using this code").performClick()
        fix = state("ABC123", left = 0)
        compose.onNodeWithText("ABC123").assertDoesNotExist()
        compose.onNodeWithText("ran out", substring = true).assertIsDisplayed()
        assertEquals(listOf("get", "cancel"), done)
    }

    @Test fun theOtherEntersItAndLearnsHowItEnded() {
        show()
        compose.onNodeWithText("Enter a code").performClick()
        compose.onNodeWithText("Connect").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("abc123")
        compose.onNodeWithText("Connect").performClick()
        assertEquals(listOf("enter ABC123"), done)
        fix = state(checking = true)
        compose.onNodeWithText("Checking the link").assertIsDisplayed()
        fix = state(result = LinkFixResult.WrongCode)
        compose.onNodeWithText("does not know this code", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Connect").assertIsEnabled()
        fix = state(result = LinkFixResult.Fixed)
        compose.onNodeWithText("Link fixed").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        assertEquals("done", done.last())
    }

    @Test fun someoneElseUsingTheCodeIsSaid() {
        fix = state(result = LinkFixResult.UsedByOther)
        show()
        compose.onNodeWithText("used by somebody else, not by Ada", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Get a code").assertIsEnabled()
    }

    @Test fun theTimeLeftNeverSaysZeroMinutes() {
        assertEquals("10 minutes left", codeTimeLeft(now.plusSeconds(600), now))
        assertEquals("1 minute left", codeTimeLeft(now.plusSeconds(119), now))
        assertEquals("Less than a minute left", codeTimeLeft(now.plusSeconds(1), now))
        assertNull(codeTimeLeft(now, now))
    }
}
