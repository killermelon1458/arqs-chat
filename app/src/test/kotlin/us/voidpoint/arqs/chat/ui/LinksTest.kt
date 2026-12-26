package us.voidpoint.arqs.chat.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import us.voidpoint.arqs.chat.ui.logic.webLinks

class LinksTest {
    private fun urls(text: String) = webLinks(text).map { it.url }

    @Test fun findsAddressesAndLeavesPunctuationOutside() {
        assertEquals(listOf("https://example.org/a?b=1"), urls("See https://example.org/a?b=1."))
        assertEquals(listOf("https://www.example.org"), urls("(www.example.org)"))
        assertEquals(listOf("https://en.example.org/A_(b)"), urls("https://en.example.org/A_(b)"))
        assertEquals(listOf("http://Example.org"), urls("HTTP://Example.org!"))
    }

    @Test fun otherTextAndSchemesAreNotLinks() {
        assertEquals(emptyList<String>(), urls("javascript:alert(1) file:///x notes.txt https:// www. a@b.org"))
    }

    @Test fun positionsCoverOnlyTheAddress() {
        val link = webLinks("go to https://example.org, now").single()
        assertEquals(6 to 25, link.start to link.end)
    }

    @Test(timeout = 5_000)
    fun aLongTailIsTrimmedInReasonableTime() {
        assertEquals(listOf("https://a.example/x"), urls("https://a.example/x" + ")".repeat(40_000)))
        assertEquals(listOf("https://a.example/x"), urls("https://a.example/x" + "].".repeat(20_000)))
    }

    @Test
    fun aVeryLongAddressStaysPlainText() {
        val prefix = "https://a.example/"
        assertEquals(1, urls(prefix + "x".repeat(4096 - prefix.length)).size)
        assertEquals(0, urls(prefix + "x".repeat(4097 - prefix.length)).size)
    }
}
