package us.voidpoint.arqs.chat.core.ports

/** The longest emoji in Unicode, a couple with two skin tones, takes 35 bytes. */
const val EMOJI_MAX_BYTES = 64

private const val ZWJ = 0x200D
private const val VARIATION = 0xFE0F
private const val KEYCAP = 0x20E3
private val SKIN_TONES = 0x1F3FB..0x1F3FF
private val FLAG_LETTERS = 0x1F1E6..0x1F1FF
private val TAGS = 0xE0020..0xE007E
private const val TAGS_END = 0xE007F

/** Unicode's Extended_Pictographic, which also reserves room for the emoji of later versions. */
private val PICTURES = arrayOf(
    0xA9..0xA9, 0xAE..0xAE, 0x203C..0x203C, 0x2049..0x2049, 0x2122..0x2122, 0x2139..0x2139, 0x2194..0x2199,
    0x21A9..0x21AA, 0x231A..0x231B, 0x2328..0x2328, 0x23CF..0x23CF, 0x23E9..0x23F3, 0x23F8..0x23FA,
    0x24C2..0x24C2, 0x25AA..0x25AB, 0x25B6..0x25B6, 0x25C0..0x25C0, 0x25FB..0x25FE, 0x2600..0x2605,
    0x2607..0x2612, 0x2614..0x2685, 0x2690..0x2705, 0x2708..0x2712, 0x2714..0x2714, 0x2716..0x2716,
    0x271D..0x271D, 0x2721..0x2721, 0x2728..0x2728, 0x2733..0x2734, 0x2744..0x2744, 0x2747..0x2747,
    0x274C..0x274C, 0x274E..0x274E, 0x2753..0x2755, 0x2757..0x2757, 0x2763..0x2767, 0x2795..0x2797,
    0x27A1..0x27A1, 0x27B0..0x27B0, 0x27BF..0x27BF, 0x2934..0x2935, 0x2B05..0x2B07, 0x2B1B..0x2B1C,
    0x2B50..0x2B50, 0x2B55..0x2B55, 0x3030..0x3030, 0x303D..0x303D, 0x3297..0x3297, 0x3299..0x3299,
    0x1F000..0x1F0FF, 0x1F10D..0x1F10F, 0x1F12F..0x1F12F, 0x1F16C..0x1F171, 0x1F17E..0x1F17F, 0x1F18E..0x1F18E,
    0x1F191..0x1F19A, 0x1F1AD..0x1F1E5, 0x1F201..0x1F20F, 0x1F21A..0x1F21A, 0x1F22F..0x1F22F, 0x1F232..0x1F23A,
    0x1F23C..0x1F23F, 0x1F249..0x1F3FA, 0x1F400..0x1F53D, 0x1F546..0x1F64F, 0x1F680..0x1F6FF, 0x1F774..0x1F77F,
    0x1F7D5..0x1F7FF, 0x1F80C..0x1F80F, 0x1F848..0x1F84F, 0x1F85A..0x1F85F, 0x1F888..0x1F88F, 0x1F8AE..0x1F8FF,
    0x1F90C..0x1F93A, 0x1F93C..0x1F945, 0x1F947..0x1FAFF, 0x1FC00..0x1FFFD,
)

private fun picture(code: Int) = PICTURES.any { code in it }

/**
 * True for exactly one emoji, with its skin tone and joined parts. Anything else, such as a letter,
 * two emoji, or added invisible characters, is not one.
 */
fun isSingleEmoji(text: String): Boolean {
    // Every code unit takes a byte or more, so this also bounds the work.
    if (text.isEmpty() || text.length > EMOJI_MAX_BYTES || text.toByteArray().size > EMOJI_MAX_BYTES) return false
    val codes = text.codePoints().toArray()
    var at = 0
    fun next(code: Int) = (codes.getOrNull(at) == code).also { if (it) at++ }

    if (codes[0] in FLAG_LETTERS) return codes.size == 2 && codes[1] in FLAG_LETTERS
    if (codes[0] == '#'.code || codes[0] == '*'.code || codes[0] in '0'.code..'9'.code) {
        at = 1
        next(VARIATION)
        return next(KEYCAP) && at == codes.size
    }
    while (true) {
        if (!picture(codes.getOrNull(at) ?: return false)) return false
        at++
        if (codes.getOrNull(at) in SKIN_TONES) at++ else next(VARIATION)
        if (codes.getOrNull(at) in TAGS) {
            // The flag of a region, such as Scotland.
            while (codes.getOrNull(at) in TAGS) at++
            return next(TAGS_END) && at == codes.size
        }
        if (at == codes.size) return true
        if (!next(ZWJ)) return false
    }
}

private operator fun IntRange.contains(code: Int?): Boolean = code != null && code >= first && code <= last

/** The same emoji with and without the mark that asks for a colored picture count as one. */
fun plainEmoji(emoji: String): String = emoji.replace("\uFE0F", "")
