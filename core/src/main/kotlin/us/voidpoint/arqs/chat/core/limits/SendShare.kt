package us.voidpoint.arqs.chat.core.limits

/**
 * The share of the send limit that files use. When the server says to slow down, its real limit is
 * lower than the one configured: the share drops to just under what the last window held, which
 * leaves room for text, and grows back by a tenth after each window without such a reply.
 */
class SendShare(private val limits: () -> ServerLimits, private val clock: () -> Long) {
    private val sent = ArrayDeque<Long>()
    private var cap: Int? = null
    private var changedAt = 0L

    /**
     * Takes one place in the current window; false when the share is used up. [reserve] places more
     * are open to the small packets that start and steer a transfer, so that a file just sent does
     * not hold up the next one. They are not given once the server has asked for less.
     */
    @Synchronized
    fun take(reserve: Int = 0): Boolean {
        val now = clock()
        val server = limits()
        while (sent.isNotEmpty() && sent.first() <= now - server.windowMillis) sent.removeFirst()
        cap?.let {
            if (now - changedAt >= server.windowMillis) {
                cap = (it + maxOf(1, it / 10)).takeIf { raised -> raised < server.fileSends }
                changedAt = now
            }
        }
        if (sent.size >= (cap?.let { minOf(server.fileSends, it) } ?: (server.fileSends + reserve))) return false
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
        val window = limits().windowMillis
        val recent = sent.count { it > now - window }
        // With no files sent there is nothing to hold back; a burst of refusals is one signal.
        if (recent == 0 || cap != null && now - changedAt < window) return
        cap = maxOf(1, recent * 9 / 10)
        changedAt = now
    }
}
