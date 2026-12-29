package us.voidpoint.arqs.chat.ui.logic

/** A web address inside a message: [start] until [end] of its text, opened as [url]. */
data class WebLink(val start: Int, val end: Int, val url: String)

private val ADDRESS = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")

private val MAX_ADDRESS_LENGTH = 4096

/** Only http, https and "www." addresses; the text shown is always the address itself. */
fun webLinks(text: String): List<WebLink> = ADDRESS.findAll(text).mapNotNull { match ->
    val address = match.value
    if (address.length > MAX_ADDRESS_LENGTH) return@mapNotNull null
    var end = address.lastIndex
    var closeParenSeen = 0
    var openParenSeen = 0
    var closeBracketSeen = 0
    var openBracketSeen = 0
    val closeParenTotal = address.count { it == ')' }
    val openParenTotal = address.count { it == '(' }
    val closeBracketTotal = address.count { it == ']' }
    val openBracketTotal = address.count { it == '[' }
    while (end >= 0) {
        val c = address[end]
        val trim = when (c) {
            '.', ',', ';', ':', '!', '?', '\'' -> true
            ')' -> closeParenTotal - closeParenSeen > openParenTotal - openParenSeen
            ']' -> closeBracketTotal - closeBracketSeen > openBracketTotal - openBracketSeen
            else -> false
        }
        if (!trim) break
        if (c == ')') closeParenSeen++
        else if (c == ']') closeBracketSeen++
        end--
    }
    val trimmed = if (end < 0) "" else address.substring(0, end + 1)
    val scheme = trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)
    val host = if (scheme) trimmed.substringAfter("//") else trimmed.substring(minOf(4, trimmed.length))
    if (host.isEmpty()) return@mapNotNull null
    // The scheme is matched by Android in lower case.
    val url = if (scheme) trimmed.substringBefore(':').lowercase() + ":" + trimmed.substringAfter(':')
    else "https://$trimmed"
    WebLink(match.range.first, match.range.first + trimmed.length, url)
}.toList()
