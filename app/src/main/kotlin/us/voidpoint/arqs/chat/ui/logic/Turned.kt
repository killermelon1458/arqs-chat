package us.voidpoint.arqs.chat.ui.logic

/** A part of a picture, from 0 to 1 on each side. */
data class Part(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Where a part of a picture as it is seen lies in the picture as it is stored, for the eight ways a camera
 * can say that it was held.
 */
fun Part.stored(orientation: Int): Part {
    fun place(x: Float, y: Float) = when (orientation) {
        2 -> 1 - x to y
        3 -> 1 - x to 1 - y
        4 -> x to 1 - y
        5 -> y to x
        6 -> y to 1 - x
        7 -> 1 - y to 1 - x
        8 -> 1 - y to x
        else -> x to y
    }
    val (ax, ay) = place(left, top)
    val (bx, by) = place(right, bottom)
    return Part(minOf(ax, bx), minOf(ay, by), maxOf(ax, bx), maxOf(ay, by))
}

/** Whether the longer side as stored is the shorter one as seen. */
fun liesOnItsSide(orientation: Int) = orientation in 5..8
