package us.voidpoint.arqs.chat.files

/**
 * Peer and provider strings are untrusted. A name is only ever displayed or suggested to the system
 * save dialog; stored files have random local names.
 */
object FileNames {
    private const val MAX_BYTES = 255
    private const val MAX_EXTENSION_CHARS = 16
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

    /** Shortens the middle of a long name, keeping its extension. */
    private fun shorten(name: String): String {
        if (name.toByteArray().size <= MAX_BYTES) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && name.length - dot <= MAX_EXTENSION_CHARS) name.substring(dot) else ""
        var stem = name.substring(0, name.length - extension.length)
        while (stem.isNotEmpty() && (stem + extension).toByteArray().size > MAX_BYTES) {
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
        }
        return (stem.trimEnd() + extension)
    }
}
