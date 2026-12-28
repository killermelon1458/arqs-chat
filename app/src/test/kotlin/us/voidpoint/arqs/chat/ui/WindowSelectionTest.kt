package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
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
