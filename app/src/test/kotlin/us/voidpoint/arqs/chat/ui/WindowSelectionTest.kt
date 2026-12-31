package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.IntRect
import java.time.Instant
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.Message
import us.voidpoint.arqs.chat.contract.MessageId
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Selecting text in a window of its own, over a chat that has its selection. The system's text menu
 * opens with the selection, and once was placed by the window behind, which crashed the app.
 */
@RunWith(RobolectricTestRunner::class)
// Before Android 9 there is no magnifier, which this test environment cannot draw.
@Config(sdk = [27])
class WindowSelectionTest {
    @get:Rule val rule = createComposeRule()

    private fun hold(word: String) {
        rule.onNodeWithText(word).performTouchInput { longClick() }
        rule.waitForIdle()
    }

    @Test fun holdingTextInAPopupOpensItsMenu() {
        rule.setContent {
            Selectable {
                Column {
                    Text("Behind")
                    AlertDialog(onDismissRequest = {}, confirmButton = {}, text = { Text("Popup") })
                }
            }
        }
        hold("Popup")
        rule.onNodeWithText("Popup").assertExists()
    }

    @Test fun holdingAMessageBesideItsMenuSelectsAndKeepsTheMenu() {
        var closed = false
        val message = Message(
            MessageId(UUID.randomUUID()), Direction.Incoming, "Beside", 1, Instant.EPOCH, null, null, null, false,
        )
        rule.setContent {
            MessageMenu(IntRect(0, 0, 200, 60), false, emptyList(), { closed = true }) {
                BubbleBody(message, false, null, null, {}, null, {})
            }
        }
        rule.onNodeWithContentDescription("Received: Beside").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals(false, closed)
    }

    @Test fun holdingTextInAViewerOpensItsMenu() {
        rule.setContent {
            Selectable {
                Column {
                    Text("Behind")
                    Window({}) { Text("Title") }
                }
            }
        }
        hold("Title")
        rule.onNodeWithText("Title").assertExists()
    }
}
