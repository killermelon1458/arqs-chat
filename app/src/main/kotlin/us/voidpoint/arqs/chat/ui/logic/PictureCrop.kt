package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.PicturePart

/** The largest zoom of the picture editor. */
const val MOST_ZOOM = 5f

/** The side of the chosen square in pixels of a picture of this size. */
fun PicturePart.side(width: Int, height: Int): Float = minOf(width, height) / zoom

/** The same part, or the nearest one that lies within the picture, so that it always fills the frame. */
fun PicturePart.within(width: Int, height: Int): PicturePart {
    val zoom = zoom.coerceIn(1f, MOST_ZOOM)
    val half = minOf(width, height) / zoom / 2
    fun place(at: Float, length: Int) = (half / length).let { edge -> if (edge >= .5f) .5f else at.coerceIn(edge, 1 - edge) }
    return PicturePart(place(x, width), place(y, height), zoom)
}

/**
 * After the picture was moved by [dx] and [dy] and enlarged by [by] about a point at [atX] and [atY] from the
 * middle of the frame. Lengths are in sides of the frame.
 */
fun PicturePart.moved(width: Int, height: Int, dx: Float, dy: Float, by: Float = 1f, atX: Float = 0f, atY: Float = 0f): PicturePart {
    val old = side(width, height)
    val next = (zoom * by).coerceIn(1f, MOST_ZOOM)
    val new = minOf(width, height) / next
    // The point under the fingers stays under them.
    val middleX = x * width + atX * old - (atX + dx) * new
    val middleY = y * height + atY * old - (atY + dy) * new
    return PicturePart((middleX / width).coerceIn(0f, 1f), (middleY / height).coerceIn(0f, 1f), next).within(width, height)
}

/** What a screen reader says about the part. */
fun PicturePart.spoken(): String = "Zoom %.1f. The frame is %d percent from the left and %d percent from the top."
    .format(java.util.Locale.US, zoom, Math.round(x * 100), Math.round(y * 100))

/** A picture being chosen or adjusted, for [target]. [before] is where an adjusted one was left. */
data class PictureDraft(val target: String, val file: String, val part: PicturePart, val before: PicturePart? = null) {
    fun encode(): String = (listOf(target, file) + listOfNotNull(part, before).flatMap { listOf(it.x, it.y, it.zoom) }).joinToString("|")

    companion object {
        const val SETUP = "setup"
        const val OWN = "own"

        fun decode(value: String): PictureDraft? = runCatching {
            val words = value.split('|')
            val parts = words.drop(2).map { it.toFloat() }.chunked(3) { (x, y, zoom) -> PicturePart(x, y, zoom) }
            require(NAME.matches(words[1]))
            PictureDraft(words[0], words[1], parts[0], parts.getOrNull(1))
        }.getOrNull()

        private val NAME = Regex("[0-9a-f-]{36}")
    }
}
