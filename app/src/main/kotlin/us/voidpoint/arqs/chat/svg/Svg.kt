package us.voidpoint.arqs.chat.svg

import android.graphics.Bitmap

/** Whether this build shows SVG drawings, and what draws them. */
object Svg {
    /** Set when the app starts, in builds with -Psvg only. */
    @Volatile var drawer: (suspend (ByteArray, SvgAsk) -> Bitmap?)? = null

    fun shows(bytes: ByteArray) = drawer != null && looksLikeSvg(bytes)

    suspend fun draw(bytes: ByteArray, ask: SvgAsk): Bitmap? = drawer?.invoke(bytes, ask)
}

private const val PROLOGUE = 64 * 1024

/**
 * Whether the first element of a file is svg, from its content and never from its name or declared
 * type. Only what may stand before that element is passed over: comments, a document type and the like.
 */
fun looksLikeSvg(bytes: ByteArray): Boolean {
    val start = String(bytes, 0, minOf(bytes.size, PROLOGUE), Charsets.ISO_8859_1)
    var at = if (start.startsWith("\u00EF\u00BB\u00BF")) 3 else 0
    while (true) {
        while (at < start.length && start[at] in " \t\r\n") at++
        val end = when {
            start.startsWith("<?", at) -> "?>"
            start.startsWith("<!--", at) -> "-->"
            // One that defines anything is refused later; its end only has to be found.
            start.startsWith("<!DOCTYPE", at) ->
                if (start.indexOf('[', at) in at until start.indexOf('>', at)) "]" else ">"
            start.startsWith("]>", at) || start.startsWith(">", at) -> ">"
            else -> return SVG_ELEMENT.matchesAt(start, at)
        }
        val found = start.indexOf(end, at)
        if (found < 0) return false
        at = found + end.length
    }
}

private val SVG_ELEMENT = Regex("""<([A-Za-z_][\w.-]*:)?svg[\s/>]""")
