package us.voidpoint.arqs.chat.core.limits

/** Only on the measuring branch: when each step of a transfer began and how long it took, and what a run overrides. */
object Meter {
    /** Takes "step id start duration bytes", in microseconds since 1970 by this device's clock. */
    @Volatile var sink: ((String) -> Unit)? = null
    /** Uploads at the same time, always. */
    @Volatile var parallel: Int? = null
    /** Bytes of pieces kept asked for. */
    @Volatile var ahead: Long? = null
    /** Instead of the live server, for an app that is set up anew. */
    @Volatile var origin: String? = null

    private val wall = System.currentTimeMillis() * 1_000 - System.nanoTime() / 1_000
    fun now(): Long = wall + System.nanoTime() / 1_000

    fun mark(step: String, id: Any?, from: Long, bytes: Long = 0, to: Long = now()) {
        sink?.invoke("$step $id $from ${to - from} $bytes")
    }

    inline fun <T> time(step: String, id: Any?, bytes: Long = 0, block: () -> T): T {
        val from = now()
        return block().also { mark(step, id, from, bytes) }
    }
}
