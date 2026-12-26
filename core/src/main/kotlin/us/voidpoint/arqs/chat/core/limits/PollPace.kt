package us.voidpoint.arqs.chat.core.limits

/**
 * How many packets one inbox request asks for. A response too large to download in time is thrown
 * away whole, so on a slow link the count follows what recently arrived quickly enough.
 */
class PollPace {
    @Volatile var most = Int.MAX_VALUE
        private set

    /** A response of [packets] and [chars] of bodies took [millis], after asking for [asked]. */
    @Synchronized
    fun received(asked: Int, packets: Int, chars: Long, millis: Long) {
        // A small response may have spent its time waiting for something to arrive.
        if (chars >= LARGE_CHARS && millis > SLOW_MS) most = maxOf(1, packets / 2)
        else if (packets >= asked && millis < FAST_MS && most <= asked) most = if (asked > 100) Int.MAX_VALUE else asked * 2
    }

    @Synchronized
    fun timedOut(asked: Int) {
        most = maxOf(1, asked / 2)
    }

    private companion object {
        const val LARGE_CHARS = 500_000L
        const val SLOW_MS = 12_000L
        const val FAST_MS = 5_000L
    }
}
