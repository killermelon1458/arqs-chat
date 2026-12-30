package us.voidpoint.arqs.chat.core.limits

/**
 * The server's limits: the one place they are written down. Everything else (file size, send share,
 * inbox batch, chunk window, memory bounds) is calculated from these.
 */
data class ServerLimits(
    val packetBytes: Long = 1_048_576,
    val sendsPerWindow: Int = 1_200,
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

/** What sending has shown about the server's packet limit. */
data class PacketCheck(
    /** The largest size it took. */
    val takenBytes: Long = 0,
    /** The smallest size it refused, and when. */
    val refusedBytes: Long? = null,
    val refusedAtMs: Long = 0,
)

/** Keeps a [PacketCheck] across restarts. */
interface PacketCheckStore {
    var check: PacketCheck
}

class MemoryPacketCheckStore : PacketCheckStore {
    @Volatile override var check = PacketCheck()
}

/** Each limit is the server-reported value, else the user's setting, else the default. */
class Limits(
    private val reported: ReportedLimits = ReportedLimits { null },
    private val user: () -> LimitValues = { LimitValues() },
    private val checks: PacketCheckStore = MemoryPacketCheckStore(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * A packet size the server refused. [FALLBACK_PACKET] is used instead until the setting is
     * changed, or for a week, since a server's limit may be raised.
     */
    val refusedPacketBytes: Long?
        get() = checks.check.let { check -> check.refusedBytes?.takeIf { clock() - check.refusedAtMs in 0 until RETRY_REFUSED_MS } }

    fun current(): ServerLimits {
        val server = reported.values() ?: LimitValues()
        val set = user()
        val default = ServerLimits()
        val packet = server.packetBytes ?: set.packetBytes ?: default.packetBytes
        return ServerLimits(
            if (packet > FALLBACK_PACKET && packet >= (refusedPacketBytes ?: Long.MAX_VALUE)) FALLBACK_PACKET else packet,
            server.sendsPerWindow ?: set.sendsPerWindow ?: default.sendsPerWindow,
            server.windowSeconds ?: set.windowSeconds ?: default.windowSeconds,
            server.inboxBatch ?: set.inboxBatch ?: default.inboxBatch,
        )
    }

    /**
     * What may be sent without risk of refusal: a size above [FALLBACK_PACKET] only once the server
     * has taken one that large. What a file is cut into cannot be changed after the other side has
     * accepted it, so this is known first.
     */
    fun sendingBytes(): Long = current().packetBytes.let { if (unchecked() == null) it else FALLBACK_PACKET }

    /** The size wanted, when the server has neither taken nor refused it yet. */
    fun unchecked(): Long? =
        current().packetBytes.takeIf { it > FALLBACK_PACKET && it > checks.check.takenBytes }

    @Synchronized
    fun packetTaken(bytes: Long) {
        val check = checks.check
        if (bytes > check.takenBytes) checks.check = PacketCheck(bytes, check.refusedBytes?.takeIf { it > bytes }, check.refusedAtMs)
    }

    /** A packet of [bytes] was refused for its size. True when a smaller one can be tried. */
    @Synchronized
    fun packetRefused(bytes: Long): Boolean {
        if (bytes <= FALLBACK_PACKET) return false
        checks.check = PacketCheck(
            checks.check.takenBytes.takeIf { it < bytes } ?: 0, minOf(bytes, refusedPacketBytes ?: bytes), clock(),
        )
        return true
    }

    /** The user changed the setting, so a refused size is tried again. */
    @Synchronized
    fun settingsChanged() {
        checks.check = checks.check.copy(refusedBytes = null, refusedAtMs = 0)
    }

    /** Another server may have other limits. */
    @Synchronized
    fun serverChanged() {
        checks.check = PacketCheck()
    }

    companion object {
        /** The ARQS source default, which every server is taken to allow. */
        const val FALLBACK_PACKET = 262_144L
        private const val RETRY_REFUSED_MS = 7L * 24 * 60 * 60 * 1000
    }
}
