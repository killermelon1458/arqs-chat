package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class IdentityStatus {
    Uninitialized,
    Available,
    TemporarilyUnavailable,
    Lost,
}

enum class EnrollmentStatus {
    Unconfigured,
    Pending,
    Active,
    Unreachable,
    Uncertain,
}

enum class ServerEnrollmentMode {
    Public,
    ProvisionRequired,
}

enum class ServerState {
    Unconfigured,
    Pending,
    Active,
    Unreachable,
    Uncertain,
    Retired,
}

enum class Trust {
    Unverified,
    Verified,
    ReplacementRequired,
    Revoked,
}

enum class RouteState {
    Missing,
    Pending,
    Active,
    Disconnected,
    CleanupPending,
    Revoked,
    /** The server stopped listing the link. The route is kept, and resumes if the same link returns. */
    Unavailable,
    /** The account that owns the link lost its key: nothing can ever revoke it. Kept for the record. */
    Unrevocable,
}

enum class Direction {
    Incoming,
    Outgoing,
}

enum class Evidence {
    Queued,
    ServerAccepted,
    PeerAccepted,
    Read,
}

enum class SendStatus {
    Queued,
    Sending,
    Waiting,
    Failed,
    ConfirmationUnknown,
    Settled,
}

enum class PairingState {
    None,
    InvitationPending,
    Review,
    ResponsePending,
    Paired,
    Expired,
    Cancelled,
}

enum class OutboxKind {
    Control,
    Message,
    Receipt,
    Profile,
    Avatar,
}

enum class OutboxState {
    Pending,
    Sending,
    Sent,
    Waiting,
    Failed,
    ConfirmationUnknown,
    Terminal,
}

/** The refusal kinds reuse this durable intent for a file cancel reply. */
enum class ReceiptKind {
    Delivered,
    Read,
    RefusedNoSpace,
    RefusedQuota,
}

enum class ReceiptState {
    Pending,
    Sending,
    Sent,
    Failed,
    Terminal,
}

enum class QuarantineState {
    Pending,
    Eligible,
    Processing,
    Expired,
    Rejected,
    Consumed,
}

enum class CleanupType {
    RouteRetire,
    ServerRetire,
    ContactRemove,
    QuarantineExpiry,
    QuarantineCleanup,
    Other,
}

enum class CleanupState {
    Pending,
    Running,
    Done,
    Failed,
    Terminal,
}

enum class Appearance {
    System,
    Light,
    Dark,
}

@Entity(tableName = "installation")
data class InstallationEntity(
    @PrimaryKey val id: Int = 1,
    val identityStatus: IdentityStatus,
    val enrollmentStatus: EnrollmentStatus,
    val displayName: String?,
    val avatarRef: String?,
    val displayNameRevision: Long,
    val appearance: Appearance,
    val accent: Int?,
    val sendReadReceipts: Boolean,
    val notificationPreviews: Boolean,
    val activeServerId: Int?,
    val updatedAtMs: Long,
    @ColumnInfo(defaultValue = "0") val avatarRevision: Long = 0,
    @ColumnInfo(defaultValue = "0") val shareAvatar: Boolean = false,
    /** Group invitations or early events refused because a limit was reached. */
    @ColumnInfo(defaultValue = "0") val groupRefusals: Int = 0,
)

@Entity(
    tableName = "contact",
    indices = [
        Index(value = ["activeIdentityId"], unique = true),
        Index(value = ["conversationId"], unique = true),
    ],
)
data class ContactEntity(
    @PrimaryKey val id: String,
    val identityId: String,
    val activeIdentityId: String?,
    val relationshipId: String?,
    val conversationId: String,
    val peerName: String?,
    val sharedNameRevision: Long,
    val nickname: String?,
    val avatarRef: String?,
    val trust: Trust,
    val blocked: Boolean,
    val muted: Boolean,
    val pairingState: PairingState,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val retiredAtMs: Long?,
    /** Comma-separated features the peer advertised; null until it advertised any. */
    val features: String? = null,
    /** A picture received from the peer; the user's own choice in [avatarRef] wins over it. */
    val receivedAvatarRef: String? = null,
    @ColumnInfo(defaultValue = "0") val receivedAvatarRevision: Long = 0,
)

@Entity(
    tableName = "conversation",
    indices = [Index(value = ["contactId"], unique = true)],
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val contactId: String,
    val draft: String?,
    val draftReplyToId: String?,
    val unreadCount: Int,
    val muted: Boolean,
    val lastMessageAtMs: Long?,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "message",
    indices = [
        Index(value = ["recipientIdentityId", "senderIdentityId", "id"], unique = true),
        Index(value = ["conversationId", "localOrder"]),
        Index(value = ["conversationId", "senderTimestampMs"]),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val localOrder: Long = 0,
    @ColumnInfo(name = "id") val messageId: String,
    val conversationId: String,
    val recipientIdentityId: String,
    val senderIdentityId: String,
    val direction: Direction,
    val contentType: String,
    val content: String,
    val contentDigest: String,
    val replyToId: String?,
    val senderTimestampMs: Long,
    val evidence: Evidence,
    val sendStatus: SendStatus?,
    val retryable: Boolean,
    val failureReason: String?,
    val acceptedAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "message_dedup",
    primaryKeys = ["recipientIdentityId", "senderIdentityId", "messageId"],
    indices = [Index(value = ["messageId"])],
)
data class MessageDedupEntity(
    val recipientIdentityId: String,
    val senderIdentityId: String,
    val messageId: String,
    val contentDigest: String,
    val localOrder: Long,
    val createdAtMs: Long,
)

@Entity(
    tableName = "message_tombstone",
    primaryKeys = ["recipientIdentityId", "senderIdentityId", "messageId"],
    indices = [Index(value = ["conversationId"])],
)
data class MessageTombstoneEntity(
    val recipientIdentityId: String,
    val senderIdentityId: String,
    val messageId: String,
    val conversationId: String,
    val deletedAtMs: Long,
    val deletionKind: String,
    val reason: String?,
)

@Entity(
    tableName = "outbox",
    indices = [
        Index(value = ["recipientIdentityId", "kind", "dedupeKey"], unique = true),
        Index(value = ["state", "nextAttemptAtMs"]),
    ],
)
data class OutboxItemEntity(
    @PrimaryKey val id: String,
    val kind: OutboxKind,
    val conversationId: String?,
    val recipientIdentityId: String?,
    val routeId: String?,
    val relationshipId: String?,
    val generation: Long,
    val dedupeKey: String,
    val payload: ByteArray?,
    val contentDigest: String?,
    val state: OutboxState,
    val attemptCount: Int,
    val nextAttemptAtMs: Long?,
    val lastError: String?,
    val terminalReason: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val postExpiryCount: Int = 0,
    val lastPostExpiryAtMs: Long? = null,
)

/** One transport packet of an outbox item. [submittedAtMs] is when the packet was created. */
@Entity(
    tableName = "outbox_attempt",
    primaryKeys = ["outboxId", "attemptNumber"],
    indices = [Index(value = ["outboxId", "submittedAtMs"])],
)
data class OutboxAttemptEntity(
    val outboxId: String,
    val attemptNumber: Int,
    val packetId: String,
    val envelope: ByteArray,
    val serializedSubmission: String,
    val submittedAtMs: Long,
    val acceptanceEvidence: Evidence?,
    val errorCode: String?,
    val errorMessage: String?,
    val terminal: Boolean,
    /** What created the packet: initial, post-expiry, manual or receipt re-arm. */
    val origin: String = "Initial",
    val requestedTtlSeconds: Int = 604_800,
    val serverExpiresAtMs: Long? = null,
    val retryCount: Int = 0,
    val retryDeadlineMs: Long? = null,
    val nextRetryAtMs: Long? = null,
    val lastSubmittedAtMs: Long? = null,
    /** Comma-separated recent submission times counted against the aggregate retry cap. */
    val rateTimesMs: String = "",
)

@Entity(
    tableName = "receipt_intent",
    indices = [Index(value = ["recipientIdentityId", "kind", "targetMessageId"], unique = true)],
)
data class ReceiptIntentEntity(
    @PrimaryKey val id: String,
    val recipientIdentityId: String,
    val kind: ReceiptKind,
    val targetMessageId: String,
    val conversationId: String,
    val state: ReceiptState,
    val attemptCount: Int,
    val nextAttemptAtMs: Long?,
    val lastError: String?,
    val terminalReason: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "server",
    indices = [Index(value = ["activeKey"], unique = true)],
)
data class ServerEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val origin: String,
    val enrollmentMode: ServerEnrollmentMode,
    val enrollmentState: ServerState,
    val credentialRef: String,
    val nodeEndpoint: String?,
    val defaultEndpoint: String?,
    val activeKey: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val retiredAtMs: Long?,
)

@Entity(
    tableName = "route",
    indices = [
        Index(value = ["linkId"], unique = true),
        Index(value = ["activeKey"], unique = true),
        Index(value = ["contactId"]),
    ],
)
data class RouteEntity(
    @PrimaryKey val id: String,
    val linkId: String,
    val contactId: String,
    val serverId: Int,
    val localEndpoint: String,
    val remoteEndpoint: String,
    val status: RouteState,
    val generation: Long,
    val activeKey: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val retiredAtMs: Long?,
)

@Entity(
    tableName = "quarantine",
    indices = [Index(value = ["state", "deadlineMs"]), Index(value = ["contactId"])],
)
data class QuarantineEntity(
    @PrimaryKey val id: String,
    val envelope: ByteArray,
    val sizeBytes: Int,
    val contactId: String?,
    val relationshipId: String?,
    val receivedAtMs: Long,
    val deadlineMs: Long,
    val state: QuarantineState,
    val terminal: Boolean,
    val processedAtMs: Long?,
    val lastError: String?,
)

@Entity(
    tableName = "cleanup_task",
    indices = [Index(value = ["state", "nextAttemptAtMs"])],
)
data class CleanupTaskEntity(
    @PrimaryKey val id: String,
    val type: CleanupType,
    val targetKind: String,
    val targetId: String,
    val state: CleanupState,
    val attemptCount: Int,
    val nextAttemptAtMs: Long?,
    val lastError: String?,
    val terminalReason: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/**
 * One contact's use of Fix link. Both roles fit in a row, because both people may make a code and
 * enter the other's. A finished row stays for a while, so that a repeated check is answered again.
 */
@Entity(tableName = "link_fix")
data class LinkFixEntity(
    @PrimaryKey val contactId: String,
    val relationshipId: String,
    val serverId: Int,
    val localEndpoint: String,
    /** The code made here. It stays after a cancel, so that a link made with it is still removed. */
    val code: String? = null,
    val codeExpiresAtMs: Long = 0,
    val codeClosed: Boolean = false,
    /** Links that existed before the code, separated by commas. */
    val codeKnown: String = "",
    /** A link made with the code that has not proved to be the contact's. */
    val strangerLinkId: String? = null,
    val strangerSinceMs: Long = 0,
    /** The contact's challenge. */
    val peerRandom: String? = null,
    val peerLinkId: String? = null,
    val peerEndpoint: String? = null,
    val answered: Boolean = false,
    /** The contact's code, entered here, until the check ends. */
    val entered: String? = null,
    val enteredKnown: String? = null,
    val redeemStarted: Boolean = false,
    val random: String? = null,
    val linkId: String? = null,
    val linkEndpoint: String? = null,
    /** The code made [linkId]; otherwise the server already had it. */
    val linkOwned: Boolean = false,
    val attempts: Int = 0,
    val nextAtMs: Long = 0,
    val deadlineMs: Long = 0,
    /** Name of the contract's result, until the user has seen it. */
    val result: String? = null,
    /** False from the moment the link became active until the rest was told. */
    val settled: Boolean = true,
    val updatedAtMs: Long,
)

@Entity(tableName = "pairing_session")
data class PairingSessionEntity(
    @PrimaryKey val id: String,
    /** Serialized session encrypted and authenticated by the injected KeyProtector. */
    val protectedPayload: ByteArray,
)

data class HeldQuarantineEntity(
    val id: String,
    val relationshipId: String?,
    val sizeBytes: Int,
    val deadlineMs: Long,
)

data class QuarantineStatsEntity(
    val count: Int,
    val bytes: Int,
)
/**
 * The file of a `file.v1` message, keyed like the message. [localName] is a random name in app
 * storage, null when the file was not kept; [refusal] is then why. One sent to a group has a single
 * row, with [GROUP_COPIES] as its relationship: each member's copy is a transfer of its own.
 */
@Entity(
    tableName = "file_transfer",
    primaryKeys = ["recipientIdentityId", "senderIdentityId", "messageId"],
    indices = [Index(value = ["conversationId"])],
)
data class FileTransferEntity(
    val recipientIdentityId: String,
    val senderIdentityId: String,
    val messageId: String,
    val conversationId: String,
    val relationshipId: String,
    val name: String,
    val mediaType: String,
    val size: Long,
    val sha256: String,
    val localName: String?,
    val refusal: String?,
    val createdAtMs: Long,
    /** Set for a file received in a group, whose transfer has an ID of its own. */
    val transferId: String? = null,
)

const val GROUP_COPIES = "group"

/** One chunked transfer, keyed by the relationship it belongs to. */
@Entity(tableName = "chunk_transfer", primaryKeys = ["context", "transferId"])
data class ChunkTransferEntity(
    val context: String,
    val transferId: String,
    val sending: Boolean,
    val state: String,
    val size: Long,
    val ref: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val reason: String?,
    val chunkCount: Int,
    val validatedCount: Int,
    val chunkSize: Long,
    val budget: Long,
    val chunkSends: Long,
    val engineFailure: String?,
    val cleanup: Boolean,
    @ColumnInfo(defaultValue = "0") val pausedByUser: Boolean = false,
    @ColumnInfo(defaultValue = "'Running'") val peerHold: String = "Running",
    @ColumnInfo(defaultValue = "0") val flowSeq: Long = 0,
    @ColumnInfo(defaultValue = "0") val peerFlowSeq: Long = 0,
    @ColumnInfo(defaultValue = "0") val stalls: Int = 0,
    @ColumnInfo(defaultValue = "0") val stalledUntil: Long = 0,
)
