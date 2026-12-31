package us.voidpoint.arqs.chat.ui.logic

/** A web address inside a message: [start] until [end] of its text, opened as [url]. */
data class WebLink(val start: Int, val end: Int, val url: String)

private val ADDRESS = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")

/** Longer than this is not an address; it stays plain text. */
private const val MAX_ADDRESS = 4096

/** Only http, https and "www." addresses; the text shown is always the address itself. */
fun webLinks(text: String): List<WebLink> = ADDRESS.findAll(text).mapNotNull { match ->
    val address = trimmed(match.value)
    if (address.length > MAX_ADDRESS) return@mapNotNull null
    val scheme = address.startsWith("http://", true) || address.startsWith("https://", true)
    val host = if (scheme) address.substringAfter("//") else address.substring(minOf(4, address.length))
    if (host.isEmpty()) return@mapNotNull null
    // The scheme is matched by Android in lower case.
    val url = if (scheme) address.substringBefore(':').lowercase() + ":" + address.substringAfter(':')
    else "https://$address"
    WebLink(match.range.first, match.range.first + address.length, url)
}.toList()

/**
 * Without trailing punctuation and closing brackets that were never opened. One pass to count and
 * one from the end, because a received text may end in very many of them.
 */
private fun trimmed(address: String): String {
    var parens = address.count { it == ')' } - address.count { it == '(' }
    var brackets = address.count { it == ']' } - address.count { it == '[' }
    var end = address.length
    while (end > 0) {
        val last = address[end - 1]
        when {
            last in ".,;:!?'" -> Unit
            last == ')' && parens > 0 -> parens--
            last == ']' && brackets > 0 -> brackets--
            else -> break
        }
        end--
    }
    return address.substring(0, end)
}
