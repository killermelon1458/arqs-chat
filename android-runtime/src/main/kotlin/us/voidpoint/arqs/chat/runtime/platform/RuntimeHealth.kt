package us.voidpoint.arqs.chat.runtime.platform

/** Why messages may not be moving. Reasons name failure kinds and code positions, never content. */
class RuntimeHealth(private val times: RetryLedger, private val clock: () -> Long) {
    enum class Area(val what: String, internal val shownAfter: Int) {
        Setup("The app could not set up sending and receiving", 1),
        Identity("This device's identity can't be read", 2),
        Sending("Messages aren't being sent", 3),
        Receiving("Messages aren't being received", 3),
        Files("A file transfer is failing", 3),
        Maintenance("Background upkeep is failing", 3),
    }

    data class Fault(val area: Area, val reason: String, val atMs: Long)

    private val faults = HashMap<Area, Fault>()
    private val counts = HashMap<Area, Int>()
    private var latest: Fault? = null

    @Volatile var onChange: () -> Unit = {}

    val lastSentAtMs: Long? @Synchronized get() = times.get(SENT)?.timeMs
    val lastReceivedAtMs: Long? @Synchronized get() = times.get(RECEIVED)?.timeMs

    /** The latest failure, kept after things work again. */
    val lastFault: Fault? @Synchronized get() = latest

    /** What is failing now, the most basic first; null while nothing has failed often enough to say. */
    @Synchronized
    fun current(): Fault? = Area.entries.firstNotNullOfOrNull { area ->
        faults[area]?.takeIf { (counts[area] ?: 0) >= area.shownAfter }
    }

    fun failed(area: Area, error: Throwable) = failed(area, describe(error))

    /** Requests in a row that got no answer from the server, with none answered since. */
    private var unanswered = 0

    /** True when the server is not answering, as opposed to answering with a refusal. */
    val unreached: Boolean @Synchronized get() = unanswered >= 2

    fun noAnswer() = changing { unanswered++ }

    /** Sends in a row that got no answer. Only a send that works ends this; receiving may go on. */
    private var unsent = 0
    val uploadsFailing: Boolean @Synchronized get() = unsent > 0
    val uploadsStuck: Boolean @Synchronized get() = unsent >= STUCK_SENDS

    /** A send that got no answer. That is the network's doing, so it is never shown as a fault. */
    fun sendUnanswered(reason: String) = changing {
        unanswered++
        unsent++
        latest = Fault(Area.Sending, reason, clock())
    }

    /** A check for messages that got no answer. */
    fun checkUnanswered(reason: String) = changing {
        unanswered++
        latest = Fault(Area.Receiving, reason, clock())
    }

    fun failed(area: Area, reason: String) = changing {
        val fault = Fault(area, reason, clock())
        faults[area] = fault
        counts[area] = (counts[area] ?: 0) + 1
        latest = fault
    }

    fun worked(area: Area) = changing {
        faults -= area
        counts -= area
    }

    fun sent() {
        changing {
            unanswered = 0
            unsent = 0
        }
        stamp(SENT)
        worked(Area.Sending)
    }

    fun received() {
        changing { unanswered = 0 }
        stamp(RECEIVED)
        worked(Area.Receiving)
    }

    private fun stamp(key: String) {
        val now = clock()
        val moved = synchronized(this) {
            // Written at most every few seconds; a transfer succeeds many times a second.
            if (now - (times.get(key)?.timeMs ?: 0) in 0 until STAMP_MS) false
            else true.also { times.put(key, Deferral(1, now)) }
        }
        if (moved) onChange()
    }

    private inline fun changing(block: () -> Unit) {
        val changed = synchronized(this) {
            val before = listOf(current()?.area, current()?.reason, unreached, uploadsFailing, uploadsStuck)
            block()
            before != listOf(current()?.area, current()?.reason, unreached, uploadsFailing, uploadsStuck)
        }
        if (changed) onChange()
    }

    private companion object {
        const val SENT = "health:sent"
        const val RECEIVED = "health:received"
        const val STAMP_MS = 5_000L
        const val STUCK_SENDS = 3

        /** Exception types and the first place in this app; messages may hold private data. */
        fun describe(error: Throwable): String {
            val chain = generateSequence(error) { it.cause }.take(4).toList()
            val place = chain.asReversed().firstNotNullOfOrNull { cause ->
                cause.stackTrace.firstOrNull { it.className.startsWith("us.voidpoint") }
            }
            return chain.joinToString(" < ") { it.javaClass.simpleName } +
                place?.let { " at ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
        }
    }
}
