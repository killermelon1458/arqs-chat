package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// The selection magnifier of later versions does not run under Robolectric.
@Config(sdk = [27])
class CopyableTextTest {
    @get:Rule val rule = createComposeRule()

    @Test fun aTapOpensTheRowAndHoldingDoesNot() {
        var opened = 0
        rule.setContent { Row(Modifier.clickable { opened++ }) { Text("Alice") } }
        rule.onNodeWithText("Alice").performTouchInput { click() }
        rule.runOnIdle { assertEquals(1, opened) }
        rule.onNodeWithText("Alice").performTouchInput { longClick() }
        rule.runOnIdle { assertEquals("holding selects instead", 1, opened) }
    }

    @Test fun allWordsOnScreenGoThroughTextOrLabel() {
        val sources = File("src/main/kotlin").walk().filter { it.extension == "kt" && it.name != "Copyable.kt" }.toList()
        assert(sources.size > 10)
        val bypass = Regex("""material3\.Text\b|BasicText\b|\bToast\b|Snackbar|\.drawText\(""")
        assertEquals(
            emptyList<String>(),
            sources.filter { bypass.containsMatchIn(it.readText()) }.map { it.name },
        )
        assertEquals(
            "Label is only for buttons, menu items, field labels and message bubbles; use Text",
            emptyList<String>(),
            sources.flatMap { file -> strayLabels(file.readText()).map { "${file.name}:$it" } },
        )
    }

    /** A window made without them would use the text menu of the window behind, and crash. */
    @Test fun everyWindowIsMadeByWindowOrAlertDialog() {
        val bare = Regex("""import androidx\.compose\.ui\.window\.(Dialog|Popup)$|material3\.AlertDialog\b|material3\.\*[\s\S]*ModalBottomSheet\(""", RegexOption.MULTILINE)
        assertEquals(
            emptyList<String>(),
            File("src/main/kotlin").walk().filter { it.extension == "kt" && it.name != "Copyable.kt" }
                .filter { bare.containsMatchIn(it.readText()) }.map { it.name }.toList(),
        )
    }

    /** The line numbers of Label calls outside the places that may use it. */
    private fun strayLabels(source: String): List<Int> {
        fun end(from: Int, open: Char, close: Char): Int {
            var depth = 0
            var at = from
            while (true) {
                if (source[at] == open) depth++
                if (source[at] == close && --depth == 0) return at
                at++
            }
        }
        val allowed = ArrayList<IntRange>()
        val controls = Regex("""\b(?:\w*Button|DropdownMenuItem|\w*Chip)\(""")
        for (match in controls.findAll(source)) {
            var last = end(match.range.last, '(', ')')
            val trailing = Regex("""\s*\{""").matchAt(source, last + 1)
            if (trailing != null) last = end(trailing.range.last, '{', '}')
            allowed += match.range.first..last
        }
        for (match in Regex("""\b(?:label|placeholder) = \{""").findAll(source)) {
            allowed += match.range.first..end(match.range.last, '{', '}')
        }
        for (match in Regex("""fun (?:BubbleBody|MessageText|Quote)\(""").findAll(source)) {
            val brace = source.indexOf('{', end(match.range.last, '(', ')'))
            allowed += match.range.first..end(brace, '{', '}')
        }
        return Regex("""(?<![\w.])Label\(""").findAll(source)
            .filter { match -> allowed.none { match.range.first in it } }
            .map { source.take(it.range.first).count { c -> c == '\n' } + 1 }.toList()
    }
}
