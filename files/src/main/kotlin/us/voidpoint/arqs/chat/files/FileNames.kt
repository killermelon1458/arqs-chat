package us.voidpoint.arqs.chat.files

/**
 * Peer and provider strings are untrusted. A name is only ever displayed or suggested to the system
 * save dialog; stored files have random local names.
 */
object FileNames {
    private const val MAX_BYTES = 255
    /** Bytes of a shortened name given to its mark and end. */
    private const val END_BYTES = 80
    private const val MARK = "\u2026"
    private const val FALLBACK = "file"
    private val TOKEN = "[A-Za-z0-9!#$&^_.+-]{1,127}"
    private val MEDIA_TYPE = Regex("$TOKEN/$TOKEN")

    fun sanitize(name: String): String {
        val last = name.substringAfterLast('/').substringAfterLast('\\')
        val clean = StringBuilder()
        var index = 0
        while (index < last.length) {
            val point = last.codePointAt(index)
            index += Character.charCount(point)
            when (Character.getType(point).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.UNASSIGNED,
                Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.PRIVATE_USE,
                -> Unit
                else -> clean.appendCodePoint(point)
            }
        }
        val trimmed = clean.toString().trim { it == '.' || it.isWhitespace() || Character.isSpaceChar(it) }
        return shorten(trimmed).ifEmpty { FALLBACK }
    }

    fun mediaType(value: String): String =
        value.lowercase().takeIf(MEDIA_TYPE::matches) ?: "application/octet-stream"

    /** Shortens the middle of a long name, keeping its end and so its extension. Linear. */
    private fun shorten(name: String): String {
        if (name.length <= MAX_BYTES && name.toByteArray().size <= MAX_BYTES) return name
        // Every char is at least one byte, so nothing further from either end can be kept.
        val head = name.take(MAX_BYTES)
        val tail = name.takeLast(MAX_BYTES)
        var start = tail.length
        var used = MARK.toByteArray().size
        while (start > 0) {
            val point = tail.codePointBefore(start)
            if (used + utf8Bytes(point) > END_BYTES) break
            used += utf8Bytes(point)
            start -= Character.charCount(point)
        }
        var end = 0
        while (end < head.length) {
            val point = head.codePointAt(end)
            // A surrogate cut off by the pre-truncation ends the head.
            if (Character.charCount(point) == 1 && Character.isSurrogate(point.toChar())) break
            if (used + utf8Bytes(point) > MAX_BYTES) break
            used += utf8Bytes(point)
            end += Character.charCount(point)
        }
        return head.substring(0, end).trimEnd() + MARK + tail.substring(start)
    }

    private fun utf8Bytes(point: Int): Int = when {
        point < 0x80 -> 1
        point < 0x800 -> 2
        point < 0x10000 -> 3
        else -> 4
    }
}
