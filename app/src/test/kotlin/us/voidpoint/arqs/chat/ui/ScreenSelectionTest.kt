package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
class ScreenSelectionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null
    private var shown = false

    private val toolbar = object : TextToolbar {
        override val status get() = if (shown) TextToolbarStatus.Shown else TextToolbarStatus.Hidden
        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {
            shown = true
            copy = onCopyRequested
            selectAll = onSelectAllRequested
        }

        override fun hide() {
            shown = false
        }
    }

    @Test fun oneSelectionCoversTheScreenAndBackClearsItFirst() {
        var left = 0
        rule.setContent {
            CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                androidx.activity.compose.BackHandler { left++ }
                Selectable(Modifier.fillMaxSize()) {
                    Column {
                        Text("first line")
                        Label("a button")
                        Text("second line")
                        Spacer(Modifier.height(300.dp))
                        Text("last line")
                    }
                }
            }
        }
        rule.onNodeWithText("first line").performTouchInput { longClick() }
        rule.waitForIdle()
        assertNotNull("Select all is offered; shown=$shown copy=${copy != null}", selectAll)
        rule.runOnUiThread { selectAll!!() }
        rule.waitForIdle()
        rule.runOnUiThread { copy!!() }
        rule.waitForIdle()
        val system = rule.activity.getSystemService(android.content.ClipboardManager::class.java)
        val copied = system.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        for (line in listOf("first line", "second line", "last line")) assert(line in copied) { copied }
        assert("button" !in copied) { copied }

        rule.onNodeWithText("first line").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals("the first Back only clears", 0, left)
        assertEquals(false, shown)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, left)
    }
}
