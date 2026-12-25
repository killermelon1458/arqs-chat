package us.voidpoint.arqs.chat.core.inbound

import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import java.util.Base64
import java.util.UUID

/** Why carrier custody may be released. Every reason is ACKed with the same uniform "received". */
enum class AckReason {
    /** Authenticated input whose durable bookkeeping (with any app effect) committed. */
    Committed,

    /** Verified duplicate of an earlier committed acceptance. */
    Duplicate,

    /** Ciphertext not yet accepted (unverified, or from an unpublished peer), held in bounded durable custody. */
    DeferredCustody,

    /** Final permanent rejection: no receipt and nothing stored for the app. */
    Rejected,
}

/** Why a delivery stays queued on the server. */
enum class RetainReason {
    Transient,

    /** Authenticated, but the sender's contact is not verified; an unpublished peer is held in custody instead. */
    ContactNotAuthorized,

    /** Authenticated contact whose route is missing or pending, so the packet cannot be bound yet. */
    RouteUnavailable,

    /** Storing deferral custody failed; a refused admission is rejected instead. */
    CustodyUnavailable,
}

sealed interface InboundDisposition {
    data class Release(val reason: AckReason) : InboundDisposition
    data class Retain(val reason: RetainReason) : InboundDisposition

    /** Terminal: stop inbound processing and await explicit recovery. */
    data object IdentityLost : InboundDisposition
}

/** Carrier endpoints of one packet, bound to the contact's route after authentication. */
data class PacketRoute(val from: UUID, val to: UUID) {
    override fun toString(): String = "PacketRoute"
}

/**
 * Durable acceptance of one sealed envelope. Blocking; call off UI threads. A [InboundDisposition.Release]
 * may only be returned after everything it depends on has committed.
 */
fun interface InboundAcceptance {
    fun accept(envelope: ByteArray, route: PacketRoute): InboundDisposition

    /**
     * Optional work with no durable effect, such as decrypting, done for the next envelope while the
     * one before it is being accepted. [accept] is then given the same array.
     */
    fun prepare(envelope: ByteArray) {}

    /** True once identity loss is recorded; nothing may then be polled or acknowledged. */
    fun identityLost(): Boolean = false
}

/**
 * Local receive bounds, applied before decoding or allocation. A poll starts at [initialBatch] and
 * the dispatcher adapts it between one and [maxBatch], the pinned ARQS server's default
 * `max_inbox_batch`: a batch of large packets can exhaust memory or the client's response cap, while
 * the inbox has no cursor, so retained deliveries filling a batch hide everything behind them.
 */
data class InboundLimits(
    val maxEnvelopeBytes: Int = 262_144,
    val maxBatch: Int = 200,
    val initialBatch: Int = minOf(16, maxBatch),
) {
    init { require(maxEnvelopeBytes in 1..MAX_ENVELOPE_CEILING && initialBatch in 1..maxBatch) }

    private companion object {
        const val MAX_ENVELOPE_CEILING = 16 * 1024 * 1024
    }
}

/** Strict outer carrier mapping (Messaging Protocol V1, "Carrier and security"). */
object CarrierEnvelope {
    val REQUIRED_HEADERS: Map<String, String> = mapOf(
        "arqs_envelope" to "v1",
        "arqs_type" to "encrypted.v1",
        "content_type" to "application/octet-stream",
        "content_transfer_encoding" to "base64",
        "content_encoding" to "identity",
        "encryption" to "hpke-ed25519.v1",
    )

    /** The sealed envelope bytes, or null if the packet can never be a valid Chat carrier. */
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** Padded to whole quanta, with the bits the padding leaves unused all zero. Text already decoded. */
    private fun canonical(body: String): Boolean {
        if (body.length % 4 != 0) return false
        val unused = when {
            body.endsWith("==") -> 0x0F
            body.endsWith("=") -> 0x03
            else -> return true
        }
        val last = body[body.length - if (unused == 0x0F) 3 else 2]
        return ALPHABET.indexOf(last) and unused == 0
    }

    fun envelopeOf(packet: CarrierPacket, limits: InboundLimits): ByteArray? {
        if (packet.version != 1) return null
        if (REQUIRED_HEADERS.any { (key, value) -> packet.headers[key] != value }) return null
        val body = packet.base64Body
        if (body.isEmpty() || body.length > (limits.maxEnvelopeBytes + 2) / 3 * 4) return null
        val bytes = try {
            Base64.getDecoder().decode(body)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > limits.maxEnvelopeBytes) return null
        // The JDK decoder tolerates missing padding and stray trailing bits; require canonical text.
        return bytes.takeIf { canonical(body) }
    }
}

enum class ProfileDecision { Apply, NoOp, Conflict, Stale }

/** Monotonic per-identity shared display name: higher wins, equal must be identical. */
fun decideProfile(storedRevision: Long, storedName: String?, revision: Long, name: String): ProfileDecision = when {
    revision > storedRevision -> ProfileDecision.Apply
    revision < storedRevision -> ProfileDecision.Stale
    storedName == null -> ProfileDecision.Apply
    storedName == name -> ProfileDecision.NoOp
    else -> ProfileDecision.Conflict
}
