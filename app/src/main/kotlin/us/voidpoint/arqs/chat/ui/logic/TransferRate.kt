package us.voidpoint.arqs.chat.ui.logic

/** Speed over the last [spanMillis] of progress samples, and what that means for the rest. */
class TransferRate(private val size: Long, private val spanMillis: Long = 20_000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var movedAt: Long? = null

    fun line(now: Long, fraction: Float): String {
        val done = (size * fraction.toDouble()).toLong()
        if (samples.isEmpty() || done > samples.last().second) movedAt = now
        samples.addLast(now to done)
        while (samples.size > 2 && now - samples.first().first > spanMillis) samples.removeFirst()
        val percent = "${(fraction * 100).toInt()}%"
        if (now - checkNotNull(movedAt) >= STALLED_MS) return "$percent · waiting for the other device"
        val (from, had) = samples.first()
        if (now - from < 3_000 || done <= had) return percent
        val rate = (done - had) * 1000 / (now - from)
        if (rate <= 0) return percent
        return "$percent · ${bytes(rate)}/s · ${left((size - done) / rate)}"
    }

    private fun bytes(n: Long) = if (n >= 1_000_000) "%.1f MB".format(n / 1e6) else "${maxOf(1, n / 1000)} KB"

    private fun left(seconds: Long) = when {
        seconds < 60 -> "less than a minute left"
        seconds < 5_400 -> "about ${(seconds + 30) / 60} min left"
        else -> "about ${(seconds + 1_800) / 3_600} h left"
    }

    private companion object {
        /** Longer than the pause when a minute's send limit is used up. */
        const val STALLED_MS = 45_000L
    }
}
