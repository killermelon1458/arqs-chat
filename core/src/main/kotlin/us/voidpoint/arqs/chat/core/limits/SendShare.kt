package us.voidpoint.arqs.chat.core.limits

/**
 * The share of the send limit that files use. It is halved when the server says to slow down, which
 * leaves room for text, and grows back by a quarter after each window without such a reply.
 */
class SendShare(private val limits: () -> ServerLimits, private val clock: () -> Long) {
    private val sent = ArrayDeque<Long>()
    private var scale = 1.0
    private var changedAt = 0L

    /** Takes one place in the current window; false when the share is used up. */
    @Synchronized
    fun take(): Boolean {
        val now = clock()
        val server = limits()
        while (sent.isNotEmpty() && sent.first() <= now - server.windowMillis) sent.removeFirst()
        if (scale < 1.0 && now - changedAt >= server.windowMillis) {
            scale = minOf(1.0, scale * 1.25)
            changedAt = now
        }
        if (sent.size >= maxOf(1, (server.fileSends * scale).toInt())) return false
        sent.addLast(now)
        return true
    }

    /** Gives back a place taken for something that turned out not to be sent. */
    @Synchronized
    fun refund() {
        sent.removeLastOrNull()
    }

    @Synchronized
    fun slowDown() {
        val now = clock()
        // A batch of refusals is one signal.
        if (scale < 1.0 && now - changedAt < 1_000) return
        scale = maxOf(1.0 / 32, scale / 2)
        changedAt = now
    }
}
