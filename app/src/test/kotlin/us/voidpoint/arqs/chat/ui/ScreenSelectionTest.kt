package us.voidpoint.arqs.chat.ui

import org.junit.Assert.assertTrue
import kotlinx.coroutines.awaitCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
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

    private var data: TextContextMenuData? = null

    /** Stands in for the platform toolbar and keeps what it was asked to show. */
    private val provider = object : TextContextMenuProvider {
        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            data = dataProvider.data()
            awaitCancellation()
        }
    }

    private fun press(label: String) {
        val item = data!!.components.filterIsInstance<TextContextMenuItem>().first { it.label == label }
        rule.runOnUiThread { with(item) { object : TextContextMenuSession { override fun close() {} }.onClick() } }
        rule.waitForIdle()
    }

    private fun copied(): String {
        press("Copy")
        val system = rule.activity.getSystemService(android.content.ClipboardManager::class.java)
        return system.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
    }

    @Test fun oneSelectionCoversTheScreenAndBackClearsItFirst() {
        var left = 0
        rule.setContent {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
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
        fun select() {
            data = null
            rule.onNodeWithText("first line").performTouchInput { longClick() }
            rule.waitForIdle()
            assertNotNull("a menu is shown", data)
        }
        fun back() {
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitForIdle()
        }
        select()
        press("Select all")
        val all = copied()
        // Everything, in the order it is on screen, and no button words.
        val at = listOf("first line", "second line", "last line").map { all.indexOf(it) }
        assertTrue(all, at.all { it >= 0 } && at == at.sorted() && "button" !in all)

        select()
        back()
        assertEquals("the first Back only clears", 0, left)
        back()
        assertEquals(1, left)

        select()
        rule.onAllNodes(isRoot()).onFirst().performTouchInput { click(bottomRight - Offset(5f, 5f)) }
        rule.waitForIdle()
        back()
        assertEquals("a tap elsewhere had cleared it, so Back leaves at once", 2, left)
    }

    @Test fun aMessagesOwnSelectionAlsoClearsOnATapElsewhereAndOnBack() {
        var left = 0
        rule.setContent {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                androidx.activity.compose.BackHandler { left++ }
                Selectable(Modifier.fillMaxSize()) {
                    OwnSelection { Label(androidx.compose.ui.text.AnnotatedString("a message")) }
                }
            }
        }
        fun select() {
            rule.onNodeWithText("a message").performTouchInput { longClick() }
            rule.waitForIdle()
        }
        fun back() {
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitForIdle()
        }
        select()
        back()
        assertEquals("the first Back only clears", 0, left)
        select()
        rule.onAllNodes(isRoot()).onFirst().performTouchInput { click(bottomRight - Offset(5f, 5f)) }
        rule.waitForIdle()
        back()
        assertEquals("the tap had cleared it", 1, left)
    }
}
