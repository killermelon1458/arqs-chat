package us.voidpoint.arqs.chat.core.limits

/**
 * How many file packets upload at once, from how long each one takes. Parallel uploads share the
 * link, so on a slow one each takes longer and fewer are run; this keeps every request far from its
 * time limit.
 */
class UploadPace {
    @Volatile var parallel = 2
        private set

    @Synchronized
    fun succeeded(millis: Long, most: Int) {
        parallel = when {
            millis > SLOW_MS -> maxOf(1, parallel / 2)
            millis < FAST_MS -> minOf(most, parallel + 1)
            else -> minOf(most, parallel)
        }
    }

    @Synchronized
    fun failed() {
        parallel = 1
    }

    private companion object {
        const val FAST_MS = 4_000L
        const val SLOW_MS = 10_000L
    }
}
