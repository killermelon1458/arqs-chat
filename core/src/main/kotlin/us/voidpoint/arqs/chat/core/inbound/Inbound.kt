package us.voidpoint.arqs.chat.core.inbound

import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import java.util.Base64

/** Why carrier custody may be released. Every reason is ACKed with the same uniform "received". */
enum class AckReason {
    /** Authenticated input whose durable bookkeeping (with any app effect) committed. */
    Committed,

    /** Verified duplicate of an earlier committed acceptance. */
    Duplicate,

    /** Unverified ciphertext held in bounded durable custody. */
    DeferredCustody,

    /** Final permanent rejection. */
    Rejected,
}

/** Why a delivery stays queued on the server. */
enum class RetainReason {
    Transient,

    /** Authenticated, but the sender is not a published, unblocked contact. */
    ContactNotAuthorized,

    /** Storing deferral custody failed; a refused admission is rejected instead. */
    CustodyUnavailable,
}

sealed interface InboundDisposition {
    data class Release(val reason: AckReason) : InboundDisposition
    data class Retain(val reason: RetainReason) : InboundDisposition

    /** Terminal: stop inbound processing and await explicit recovery. */
    data object IdentityLost : InboundDisposition
}

/**
 * Durable acceptance of one sealed envelope. Blocking; call off UI threads. A [InboundDisposition.Release]
 * may only be returned after everything it depends on has committed.
 */
fun interface InboundAcceptance {
    fun accept(envelope: ByteArray): InboundDisposition

    /** True once identity loss is recorded; nothing may then be polled or acknowledged. */
    fun identityLost(): Boolean = false
}

/** Local receive bounds, applied before decoding or allocation. */
data class InboundLimits(val maxEnvelopeBytes: Int = 262_144, val maxBatch: Int = 16) {
    init { require(maxEnvelopeBytes in 1..MAX_ENVELOPE_CEILING && maxBatch > 0) }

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
        return bytes.takeIf { Base64.getEncoder().encodeToString(it) == body }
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
