package us.voidpoint.arqs.chat.ui.logic

/** A web address inside a message: [start] until [end] of its text, opened as [url]. */
data class WebLink(val start: Int, val end: Int, val url: String)

private val ADDRESS = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")

/** Only http, https and "www." addresses; the text shown is always the address itself. */
fun webLinks(text: String): List<WebLink> = ADDRESS.findAll(text).mapNotNull { match ->
    var address = match.value
    while (address.isNotEmpty() && (address.last() in ".,;:!?'" || unopened(address, '(', ')') || unopened(address, '[', ']'))) {
        address = address.dropLast(1)
    }
    val scheme = address.startsWith("http://", true) || address.startsWith("https://", true)
    val host = if (scheme) address.substringAfter("//") else address.substring(minOf(4, address.length))
    if (host.isEmpty()) return@mapNotNull null
    // The scheme is matched by Android in lower case.
    val url = if (scheme) address.substringBefore(':').lowercase() + ":" + address.substringAfter(':')
    else "https://$address"
    WebLink(match.range.first, match.range.first + address.length, url)
}.toList()

private fun unopened(address: String, open: Char, close: Char) =
    address.last() == close && address.count { it == close } > address.count { it == open }
