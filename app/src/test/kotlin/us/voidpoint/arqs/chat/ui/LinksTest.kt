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

    @Test(timeout = 2000)
    fun longTrailingSuffixIsTrimmedQuickly() {
        assertEquals(listOf("https://a.example/x"), urls("https://a.example/x" + ")".repeat(40000)))
        assertEquals(listOf("https://a.example/x"), urls("https://a.example/x" + "]".repeat(20000) + ".".repeat(20000)))
    }

    @Test(timeout = 2000)
    fun addressLongerThan4096IsNotALink() {
        val prefix = "https://a.example/"
        val text = prefix + "x".repeat(4096 - prefix.length + 1)
        assertEquals(emptyList<String>(), urls(text))
    }

    @Test
    fun addressExactly4096IsStillALink() {
        val prefix = "https://a.example/"
        val suffix = "x".repeat(4096 - prefix.length)
        val text = prefix + suffix
        assertEquals(listOf(text), urls(text))
    }
}
