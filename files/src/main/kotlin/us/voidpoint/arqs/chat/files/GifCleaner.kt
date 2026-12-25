package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream

/**
 * Drops comments, application blocks other than the animation loop, and anything after the trailer.
 * Frames, colour tables and timing are copied unchanged.
 */
internal object GifCleaner {
    fun clean(b: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(b.size)
        fun u8(at: Int) = b[at].toInt() and 0xff
        fun table(flags: Int) = if (flags and 0x80 != 0) 3 shl (flags and 7) + 1 else 0

        /** The position after a chain of sub-blocks and its terminator. */
        fun skip(from: Int): Int {
            var at = from
            while (u8(at) != 0) at += u8(at) + 1
            return at + 1
        }

        var at = 13 + table(u8(10))
        out.write(b, 0, at)
        while (true) {
            when (u8(at)) {
                0x3b -> {
                    out.write(0x3b)
                    return out.toByteArray()
                }
                0x2c -> {
                    val end = skip(at + 10 + table(u8(at + 9)) + 1)
                    out.write(b, at, end - at)
                    at = end
                }
                0x21 -> {
                    val end = skip(at + 2)
                    when (u8(at + 1)) {
                        0xf9 -> out.write(b, at, end - at)
                        0xff -> loop(b, at)?.let { out.write(it) }
                    }
                    at = end
                }
                else -> return null
            }
        }
    }

    /** The loop count block, rebuilt so that nothing else can travel in it. */
    private fun loop(b: ByteArray, at: Int): ByteArray? {
        if (b.size < at + 18 || b[at + 2].toInt() != 11 || b[at + 14].toInt() != 3 || b[at + 15].toInt() != 1) return null
        val name = String(b, at + 3, 11, Charsets.ISO_8859_1)
        if (name != "NETSCAPE2.0" && name != "ANIMEXTS1.0") return null
        return b.copyOfRange(at, at + 18) + 0.toByte()
    }
}
