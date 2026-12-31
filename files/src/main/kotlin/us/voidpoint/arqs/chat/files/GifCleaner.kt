package us.voidpoint.arqs.chat.files

/**
 * Drops comments, application blocks other than the animation loop, and anything after the trailer.
 * Frames, colour tables and timing are copied unchanged.
 */
internal object GifCleaner {
    fun clean(b: PhotoBytes): CleanedSource? {
        val out = PieceList()
        fun table(flags: Int) = if (flags and 0x80 != 0) 3 shl (flags and 7) + 1 else 0

        /** The position after a chain of sub-blocks and its terminator. */
        fun skip(from: Long): Long {
            var at = from
            while (b.u8(at) != 0) at += b.u8(at) + 1
            return at + 1
        }

        var at = 13L + table(b.u8(10))
        out.copy(0, at)
        while (true) {
            when (b.u8(at)) {
                0x3b -> {
                    out.add(byteArrayOf(0x3b))
                    return CleanedSource(b.source, out.pieces)
                }
                0x2c -> {
                    val end = skip(at + 10 + table(b.u8(at + 9)) + 1)
                    out.copy(at, end)
                    at = end
                }
                0x21 -> {
                    val end = skip(at + 2)
                    when (b.u8(at + 1)) {
                        0xf9 -> out.copy(at, end)
                        0xff -> loop(b, at)?.let { out.add(it) }
                    }
                    at = end
                }
                else -> return null
            }
        }
    }

    /** The loop count block, rebuilt so that nothing else can travel in it. */
    private fun loop(b: PhotoBytes, at: Long): ByteArray? {
        if (b.size < at + 18 || b.u8(at + 2) != 11 || b.u8(at + 14) != 3 || b.u8(at + 15) != 1) return null
        val name = b.text(at + 3, 11)
        if (name != "NETSCAPE2.0" && name != "ANIMEXTS1.0") return null
        return b.copy(at, at + 18) + 0.toByte()
    }
}
