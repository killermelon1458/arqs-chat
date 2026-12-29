package us.voidpoint.arqs.chat.core.outbound

import java.util.UUID
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.SendStatus

/**
 * Operational values of the V1 outbound delivery policy. The defaults are the owner-approved ones;
 * changing them needs qualification or approval. [maxPayloadBytes] and [receiptRearmIntervalMs] are
 * implementation limits that the policy does not set.
 */
data class OutboundPolicy(
    val ttlSeconds: Int = 604_800,
    val retryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L, 3_600_000L, 21_600_000L),
    val jitter: Double = 0.2,
    val retryHorizonMs: Long = 86_400_000L,
    val retriesPerMinute: Int = 60,
    val maxPostExpiry: Int = 2,
    val postExpirySpacingMs: Long = 86_400_000L,
    val maxPayloadBytes: Int = 131_072,
    val receiptRearmIntervalMs: Long = 3_600_000L,
    /**
     * A packet submitted less than this ago gets no early resend, so that an event crossing it on
     * the way does not use up the message's only one.
     */
    val earlyResendMinAgeMs: Long = 60_000L,
    val unavailableDeferMs: Long = 300_000L,
) {
    init {
        require(ttlSeconds > 0 && retryDelaysMs.isNotEmpty() && retryDelaysMs.all { it > 0 })
        require(jitter >= 0.0 && jitter < 1.0 && retryHorizonMs > 0)
        require(retriesPerMinute in 1..60 && maxPostExpiry >= 0 && postExpirySpacingMs >= 0)
        require(maxPayloadBytes > 0 && receiptRearmIntervalMs >= 0 && unavailableDeferMs > 0)
        require(earlyResendMinAgeMs >= 0)
    }
}

enum class OutboundKind { Message, Receipt, Profile, Avatar, Control }
enum class OutboundState { Pending, Sending, Sent, Waiting, Failed, ConfirmationUnknown, Terminal }

/** What created a packet attempt. */
enum class PacketOrigin { Initial, PostExpiry, Manual, Rearm, Early }

/** One logical event awaiting delivery. [recipient] is the peer's identity. */
data class OutboundItem(
    val id: String,
    val kind: OutboundKind,
    val conversationId: UUID,
    val recipient: String,
    val routeId: String,
    val relationshipId: String,
    val generation: Long,
    val key: String,
    val payload: ByteArray?,
    val state: OutboundState,
    val submissions: Int,
    val nextAttemptAtMs: Long?,
    val lastError: String?,
    val terminalReason: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Automatic resubmissions of either kind (post-expiry and early), and the time of the last. */
    val postExpiryCount: Int = 0,
    val lastPostExpiryAtMs: Long? = null,
)

/** One transport packet: fixed ID and request, with its own retry budget. */
data class OutboundPacket(
    val itemId: String,
    val number: Int,
    val packetId: UUID,
    val envelope: ByteArray,
    /** Serialized request without the body; see [PacketRequest]. */
    val request: String,
    val origin: PacketOrigin,
    val requestedTtlSeconds: Int,
    val createdAtMs: Long,
    val lastSubmittedAtMs: Long? = null,
    val retryCount: Int = 0,
    val retryDeadlineMs: Long? = null,
    val nextRetryAtMs: Long? = null,
    val accepted: Boolean = false,
    val serverExpiresAtMs: Long? = null,
    val errorCode: String? = null,
    val terminal: Boolean = false,
    /** Recent submissions that count against the aggregate retry cap. */
    val rateTimesMs: List<Long> = emptyList(),
)

/** The exact verified binding a new packet may use. */
data class OutboundPath(
    val recipient: String,
    val relationshipId: String,
    val routeId: String,
    val generation: Long,
    val from: UUID,
    val to: UUID,
)

sealed interface PathResult {
    data class Ready(val path: OutboundPath) : PathResult

    /**
     * [permanent] stops automatic work; otherwise the item is deferred. [queueOn] is the path a
     * new text is held for while its link is missing.
     */
    data class Unavailable(val code: ErrorCode, val permanent: Boolean, val queueOn: OutboundPath? = null) : PathResult
}

/** An outgoing history row. [digest] is the SHA-256 (hex) of the encoded protected event. */
data class OutboundMessage(
    val id: UUID,
    val conversationId: UUID,
    val recipient: String,
    val text: String,
    val replyTo: UUID?,
    val digest: String,
    val evidence: Evidence,
    val status: SendStatus?,
    val retryable: Boolean,
    val failure: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val contentType: String = TEXT_CONTENT,
)

const val TEXT_CONTENT = "text.v1"
const val FILE_CONTENT = "file.v1"

/** What a queued reply to a peer says about one of its messages. */
enum class ReplyIntent { Delivered, Read, RefusedNoSpace, RefusedQuota }

data class ReceiptRequest(
    val id: String,
    val recipient: String,
    val conversationId: UUID,
    val targetMessageId: UUID,
    val intent: ReplyIntent,
    val createdAtMs: Long,
    /** Set for a message of this group. */
    val groupId: String? = null,
)

enum class ReceiptProgress { Pending, Sending, Sent, Failed }
