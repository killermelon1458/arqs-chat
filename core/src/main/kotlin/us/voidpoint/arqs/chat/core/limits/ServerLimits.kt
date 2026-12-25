package us.voidpoint.arqs.chat.core.limits

/**
 * The server's limits: the one place they are written down. Everything else (file size, send share,
 * inbox batch, chunk window, memory bounds) is calculated from these.
 */
data class ServerLimits(
    val packetBytes: Long = 262_144,
    val sendsPerWindow: Int = 600,
    val windowSeconds: Int = 60,
    val inboxBatch: Int = 200,
) {
    /** What files may use of the send limit; the rest stays free for text and control packets. */
    val fileSends: Int get() = maxOf(1, (sendsPerWindow * 4L / 5).toInt())
    val windowMillis: Long get() = windowSeconds * 1_000L
}

/** Some of the limits, from one source. */
data class LimitValues(
    val packetBytes: Long? = null,
    val sendsPerWindow: Int? = null,
    val windowSeconds: Int? = null,
    val inboxBatch: Int? = null,
)

/**
 * What the server itself reports. ARQS `GET /limits` plugs in here once it exists
 * (docs/technical/ARQS_LIMITS_PROPOSAL.md); until then nothing is asked and nothing is probed.
 */
fun interface ReportedLimits {
    fun values(): LimitValues?
}

/** Each limit is the server-reported value, else the user's setting, else the default. */
class Limits(
    private val reported: ReportedLimits = ReportedLimits { null },
    private val user: () -> LimitValues = { LimitValues() },
) {
    /** A packet size the server refused; the default is used until the setting is changed. */
    @Volatile var refusedPacketBytes: Long? = null
        private set

    fun current(): ServerLimits {
        val server = reported.values() ?: LimitValues()
        val set = user()
        val default = ServerLimits()
        val packet = server.packetBytes ?: set.packetBytes ?: default.packetBytes
        return ServerLimits(
            if (packet == refusedPacketBytes) default.packetBytes else packet,
            server.sendsPerWindow ?: set.sendsPerWindow ?: default.sendsPerWindow,
            server.windowSeconds ?: set.windowSeconds ?: default.windowSeconds,
            server.inboxBatch ?: set.inboxBatch ?: default.inboxBatch,
        )
    }

    /** True when there was a larger size than the default to fall back from. */
    @Synchronized
    fun packetRefused(): Boolean {
        val packet = current().packetBytes
        if (packet <= ServerLimits().packetBytes) return false
        refusedPacketBytes = packet
        return true
    }

    /** The user changed the setting, so it is tried again. */
    @Synchronized
    fun settingsChanged() {
        refusedPacketBytes = null
    }
}
