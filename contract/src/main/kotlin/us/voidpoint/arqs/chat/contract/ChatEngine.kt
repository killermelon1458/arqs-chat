package us.voidpoint.arqs.chat.contract

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

const val CONTRACT_VERSION = 1
const val APPLICATION_CONTEXT = "us.voidpoint.arqs.chat"

@JvmInline value class ContactId(val value: UUID)
@JvmInline value class ConversationId(val value: UUID)
@JvmInline value class MessageId(val value: UUID)
@JvmInline value class OperationId(val value: UUID)
@JvmInline value class SessionId(val value: UUID)
@JvmInline value class ReviewHandle(val value: UUID)
@JvmInline value class ForegroundToken(val value: UUID)
@JvmInline value class AvatarRef(val value: String)

enum class ErrorCode {
    SetupRequired, KeyUnavailable, IdentityLost, Invalid, Oversize, Unsupported,
    /** The clock went backwards; invitations wait for [Command.ConfirmClock]. */
    ClockChanged,
    Expired, Cancelled, PairingMismatch, VerificationRequired, ReplacementRequired,
    WrongOrigin, NicknameConflict, Blocked, RouteUnavailable, CleanupPending,
    Temporary, RateLimited, Uncertain, TerminalSend, StorageUnavailable, Permission,
    /** A fault in the app itself; [ChatError.details] says where. */
    Unexpected
}

enum class NextAction { None, Retry, Review, OpenSettings, RestoreRoute, ConfirmReset }

data class ChatError(
    val code: ErrorCode,
    val retryable: Boolean,
    val nextAction: NextAction,
    /** Text that can be copied into a report; holds no private data. */
    val details: String? = null,
)

sealed interface Admission<out T> {
    data class Accepted<T>(val value: T, val operation: OperationId? = null) : Admission<T>
    data class Rejected(val error: ChatError) : Admission<Nothing>
}

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Data<T>(val value: T) : Load<T>
    data class Failed(val error: ChatError) : Load<Nothing>
}

enum class IdentityStatus { Uninitialized, Available, TemporarilyUnavailable, Lost }
enum class EnrollmentStatus { Unconfigured, Pending, Active, Unreachable, Uncertain }
enum class Appearance { System, Light, Dark }
enum class Trust { Unverified, Verified, ReplacementRequired, Revoked }
/** [Unavailable]: the server stopped listing the link; messages wait in case the same link returns. */
enum class Route { Missing, Pending, Active, Disconnected, CleanupPending, Revoked, Unavailable }
enum class Direction { Incoming, Outgoing }
enum class Evidence { Queued, ServerAccepted, PeerAccepted, Read }
enum class SendStatus { Queued, Sending, Waiting, Failed, ConfirmationUnknown, Settled }
enum class ReplyAvailability { Available, Missing, Deleted }

data class Installation(
    val identity: IdentityStatus,
    val enrollment: EnrollmentStatus,
    val displayName: String?,
    val fingerprint: String?,
    val avatar: AvatarRef?,
    val serverOrigin: String?,
    val error: ChatError? = null,
    /** A picture chosen before pictures were shared; it is not sent until [Command.ShareAvatar]. */
    val avatarAwaitingConsent: Boolean = false,
    /** The saved server key cannot be read and never will; [Command.ConnectAgain] replaces it. */
    val serverKeyLost: Boolean = false,
)

/** The color theme of a new installation, Forest. */
const val DEFAULT_THEME: Int = 0xFF123B32.toInt()

data class Preferences(
    val appearance: Appearance,
    /** The color theme, or null for the phone's own colors. */
    val accent: Int?,
    val sendReadReceipts: Boolean,
    val notificationPreviews: Boolean,
)

data class ConversationSummary(
    val id: ConversationId,
    val contact: ContactId,
    val title: String,
    val avatar: AvatarRef?,
    val preview: String?,
    val updatedAt: Instant?,
    val unread: Int,
    val muted: Boolean,
    val trust: Trust,
    val route: Route,
    val draft: Draft?,
    val outgoingEvidence: Evidence?,
    /** The contact's build has said that it can receive files. */
    val acceptsFiles: Boolean = false,
    val groupSupport: GroupSupport = GroupSupport.Unknown,
    /** This build and the contact's know reactions. */
    val canReact: Boolean = false,
)

/** One person's reaction to a message. */
data class Reaction(
    /** One emoji, which this phone may not be able to draw. */
    val emoji: String,
    /** The local label of who reacted. */
    val by: String,
    val own: Boolean,
)

/** What a contact's build has said about group chats. [Unknown] until it has said anything. */
enum class GroupSupport { Unknown, No, Yes }

/** [Invited] and [Waiting] are a pending setup; [Waiting] means this user has agreed. */
enum class GroupState { Invited, Waiting, Active, Declined, Cancelled, Expired, Left }

enum class GroupAnswer { None, Accepted, Declined, Cancelled, Left }

/** What this device still needs before it can join a group with this member. */
enum class GroupRequirement { Ready, NotPaired, Blocked, SupportUnknown, NeedsUpdate }

data class GroupMemberView(
    val fingerprint: String,
    /** Null for this user and for someone this device is not paired with. */
    val contact: ContactId?,
    /** The local label, or a fingerprint prefix; for this user, the own display name. */
    val label: String,
    /** A name the creator sent for someone not paired here. Show it as unconfirmed. */
    val invitedName: String?,
    val isSelf: Boolean,
    val isCreator: Boolean,
    /** Only what this device heard from the member directly. */
    val answer: GroupAnswer,
    val requirement: GroupRequirement,
    /** An event of this group has not been acknowledged by this member. */
    val sending: Boolean,
)

data class GroupView(
    val conversation: ConversationId,
    val title: String,
    /** The user's own name for the group, if any. */
    val localName: String?,
    val state: GroupState,
    val createdByYou: Boolean,
    val members: List<GroupMemberView>,
    /** Set while the setup is pending. */
    val expiresAt: Instant?,
    val canAccept: Boolean,
    val muted: Boolean,
    val unread: Int,
    /** Active, with someone to write to, and everyone in it still trusted. */
    val canSend: Boolean = false,
    /** Why an active group cannot be written to: Blocked, VerificationRequired, or nobody is left. */
    val sendBlockedBy: ErrorCode? = null,
    val preview: String? = null,
    val updatedAt: Instant = Instant.EPOCH,
    val draft: Draft? = null,
    val outgoingEvidence: Evidence? = null,
    /** As [canSend], with a member whose app takes files in groups. */
    val canSendFiles: Boolean = false,
    /** As [canSend], with a member whose app knows reactions. */
    val canReact: Boolean = false,
)

/** A line of the history that is not a message. Its [Message.sender] is who it is about. */
enum class MessageNotice { MemberLeft }

/** One intended recipient of a sent group message. */
data class RecipientDelivery(
    /** Full fingerprint. */
    val member: String,
    val label: String,
    val evidence: Evidence,
    val sendStatus: SendStatus?,
    val leftBeforeArrival: Boolean,
    /** For a file, how its copy for this member stands; null before it is offered. */
    val transfer: TransferState? = null,
    /** When this phone learned that the member has read it; null for what was read before that was kept. */
    val readAt: Instant? = null,
)

data class ContactView(
    val id: ContactId,
    val conversation: ConversationId,
    val peerName: String?,
    val nickname: String?,
    val avatar: AvatarRef?,
    val fingerprint: String?,
    val trust: Trust,
    val route: Route,
    val routeOrigin: String?,
    val blocked: Boolean,
    val muted: Boolean,
    /** What to call this contact everywhere: the same label as the list and notifications. */
    val label: String = nickname ?: peerName ?: "Unnamed contact",
    /** [avatar] was set on this device and is not the one the contact shares. */
    val ownChoice: Boolean = false,
)

/** Someone blocked, or removed with cleanup still unfinished. */
data class HeldContact(
    val id: ContactId,
    val label: String,
    val fingerprint: String,
    val blocked: Boolean,
    val cleanupPending: Boolean,
)

data class Reply(
    val target: MessageId,
    val preview: String?,
    val availability: ReplyAvailability,
    /** In a group, who wrote the quoted message. */
    val sender: String? = null,
)

data class Message(
    val id: MessageId,
    val direction: Direction,
    val text: String,
    val order: Long,
    val timestamp: Instant,
    val reply: Reply?,
    val evidence: Evidence?,
    val sendStatus: SendStatus?,
    val retryable: Boolean = false,
    val error: ChatError? = null,
    /** Set for a file; [text] is then its name. */
    val attachment: Attachment? = null,
    /**
     * The server accepted it and the other device never confirmed it, and it will not arrive by
     * itself: the server's copy expired or the link changed. [Command.RetryMessage] sends it again
     * under the same ID.
     */
    val unconfirmed: Boolean = false,
    /** In a group, the full fingerprint of who wrote it; null in a direct chat. */
    val sender: String? = null,
    /** In a group, one entry for each intended recipient of an outgoing message. */
    val deliveries: List<RecipientDelivery> = emptyList(),
    /** Set for a line that is not a message; [text] is then empty. */
    val notice: MessageNotice? = null,
    /** When the sender's device says a received message was written; null for an own message. */
    val writtenAt: Instant? = null,
    val reactions: List<Reaction> = emptyList(),
)

/** Why a file was not kept, or why its recipient refused it. */
enum class FileRefusal { NoSpace, Quota }

/**
 * A file of a message. [name] and [mediaType] are sanitized but untrusted. [available] is true when
 * the bytes are stored here.
 */
data class Attachment(
    val name: String,
    val mediaType: String,
    val size: Long,
    val available: Boolean,
    val refusal: FileRefusal? = null,
    /** Set for a file that travels in several packets. */
    val transfer: TransferState? = null,
)

enum class TransferPhase { Offered, Active, Done, Failed, Cancelled }

/** Why an unfinished transfer is not moving. */
enum class TransferHold {
    /** Over the limit for mobile data and not confirmed for it; it goes on over Wi-Fi. */
    WaitingForWifi,
    /** The sender waits for Wi-Fi. */
    TheyWaitForWifi,
    /**
     * Asked for while too many downloads were running, or a group member's copy that waits for its
     * turn; it starts by itself.
     */
    Queued,
    /** This user paused it; it waits for [Command.ResumeFile]. */
    ByYou,
    /** Both paused it; it goes on once each has resumed. */
    ByBoth,
    ByThem,
    /** This device waits at its resend limit and tries again at [TransferState.retryAt]. */
    Stalled,
    /** The other device waits at its resend limit and will try again. */
    TheyStalled,
}

/** [fraction] of the file that has arrived (receiving) or been sent once (sending). */
data class TransferState(
    val phase: TransferPhase,
    val fraction: Float,
    val hold: TransferHold? = null,
    val retryAt: Instant? = null,
    /** Who cancelled or declined it; null when it was not cancelled by either user. */
    val cancelled: Cancelled? = null,
)

enum class Cancelled { ByYou, ByThem, ByYouTooLate }

/** Which input set the largest file that can be sent. */
enum class FileLimitCause { PacketLimit, Memory, Storage }

data class FileAllowance(val maxBytes: Long, val cause: FileLimitCause)

/**
 * [bytes] are sent unchanged. A [caption] is a separate text message placed directly before the file:
 * both are admitted, or neither.
 */
class SendFile(
    val requestId: UUID,
    val conversation: ConversationId,
    val name: String,
    val mediaType: String,
    val bytes: ByteArray,
    val caption: SendText? = null,
    /** For a file too large to hand over as bytes: its content, which the engine copies. [bytes] is then empty. */
    val source: java.io.File? = null,
    /** The user agreed to use mobile data for all of it. */
    val mobileData: Boolean = false,
)

data class Draft(val text: String, val replyTo: MessageId?, val replySender: String? = null)
data class HistoryWindow(val beforeOrder: Long?, val limit: Int)
data class MessagePage(val messages: List<Message>, val nextBeforeOrder: Long?)
data class SearchQuery(val text: String, val after: String?, val limit: Int)
data class SearchHit(
    val conversation: ConversationId,
    val message: MessageId?,
    val preview: String,
    /** The row of the message, which tells two with the same ID apart. */
    val order: Long? = null,
)
data class SearchPage(val hits: List<SearchHit>, val next: String?)
/** A stored pairing that cannot be read. [canSetAside] is false while it may still become readable. */
data class UnreadablePairing(val rowId: String, val keyLost: Boolean, val canSetAside: Boolean)

/** Why nothing can currently be sent to or received from the server. */
enum class ConnectionProblem {
    Unreachable,

    /** The handshake failed, not over the certificate, and this device has no TLS 1.3. */
    TlsVersion,
    CertificateExpired,
    CertificateNotYetValid,
    CertificateUntrusted,
    CertificateWrongName,
    Certificate,

    /** A secure connection failed for a reason that is not known. */
    Insecure,
}

/** The Advanced server settings; null means the default. */
data class LimitSettings(
    val packetKib: Int? = null,
    val sendsPerMinute: Int? = null,
    /** The server refused this packet size, so the default is used until the setting changes. */
    val refusedPacketKib: Int? = null,
)

/** The largest file, in bytes, that downloads by itself on each kind of network. */
data class DownloadLimits(val wifi: Long = DEFAULT_WIFI, val mobile: Long = DEFAULT_MOBILE) {
    companion object {
        const val NEVER = 0L
        const val NO_LIMIT = Long.MAX_VALUE
        const val DEFAULT_WIFI = 1L shl 30
        const val DEFAULT_MOBILE = 25L shl 20
        /** In groups, on every network. */
        const val DEFAULT_GROUP = 5L shl 20
    }
}

data class Diagnostics(
    val enrollment: EnrollmentStatus,
    val lastActivity: Instant?,
    val error: ChatError?,
    /** Received data that was dropped unread and not yet acknowledged. It names no sender. */
    val lostMessages: Int = 0,
    val lossMark: Long = 0,
    /** Received data kept until its pairing or contact is complete. */
    val waitingMessages: Int = 0,
    val unreadablePairings: List<UnreadablePairing> = emptyList(),
    /** Trust the user approved that no contact shows. */
    val incompletePairings: List<IncompletePairing> = emptyList(),
    /** Blocked people, and removed ones with unfinished cleanup, who are in no other list. */
    val held: List<HeldContact> = emptyList(),
    /** Server links that could not or must not be removed and may remain. */
    val linksLeftBehind: Int = 0,
    /** Unreadable pairings the user moved aside; their links and trust cannot be told. */
    val setAsidePairings: Int = 0,
    val connection: ConnectionProblem? = null,
    /** Exception types behind an unexplained connection problem, for the user to copy. */
    val connectionDetails: String? = null,
    val limits: LimitSettings = LimitSettings(),
    /** The network just changed and no request has finished on the new one yet. */
    val reconnecting: Boolean = false,
    /** The server has stopped answering. */
    val unreached: Boolean = false,
    /** Sends got no answer, something still waits to be sent, and none has worked since. */
    val uploadsFailing: Boolean = false,
    /** Several sends in a row got no answer. */
    val uploadsStuck: Boolean = false,
    /** Something is being sent or received, or waits to be. */
    val busy: Boolean = false,
    /** For every chat without its own, and those that have their own, by conversation. */
    val downloads: DownloadLimits = DownloadLimits(),
    val chatDownloads: Map<ConversationId, DownloadLimits> = emptyMap(),
    /** For every group without its own. */
    val groupDownloads: DownloadLimits = DownloadLimits(DownloadLimits.DEFAULT_GROUP, DownloadLimits.DEFAULT_GROUP),
    /** Group invitations and early group events refused because a limit was reached. */
    val refusedGroupEvents: Int = 0,
    /** Saved pairings whose protection key is lost, which the user may set aside together. */
    val lostKeyPairings: Set<String> = emptySet(),
    /** Why messages are not moving now, or null. */
    val problem: DeliveryProblem? = null,
    /** The latest failure, also after things work again. */
    val lastProblem: DeliveryProblem? = null,
    val lastSentAt: Instant? = null,
    val lastReceivedAt: Instant? = null,
)

/** A failure in words for the user; it holds no identity, key or message data. */
data class DeliveryProblem(val what: String, val reason: String, val at: Instant)

/** Whether the app's own authenticated connection works. */
data class OwnConnection(val passed: Boolean, val note: String)

/** How one contact's broken link is being fixed on this device. */
data class LinkFix(
    val contact: ContactId,
    /** The code to give to the contact, while one is open. */
    val code: String?,
    val codeExpiresAt: Instant?,
    /** A link was made and the two apps are checking each other. */
    val checking: Boolean,
    /** Until acknowledged or tried again. */
    val result: LinkFixResult?,
)

enum class LinkFixResult {
    Fixed,
    /** The server does not know the entered code. */
    WrongCode,
    /** The entered code ran out or was already used. */
    CodeUsedUp,
    /** The entered code was made on this device. */
    OwnCode,
    /** The code made here ran out unused. */
    CodeExpired,
    /** Somebody else used the code made here. Their link was removed. */
    UsedByOther,
    /** The contact's app did not confirm the link, which was removed. */
    NoAnswer,
    /** The server could not be reached in time. */
    NoServer,
}

enum class PairingMode { IdentityOnly, Combined }
enum class PairingRole { Initiator, Responder }
enum class PairingSource { Camera, Paste, File }
enum class PairingStage { Invitation, Review, Response, IdentityOnly, Paired, Expired, Cancelled }

data class PairingView(
    val id: SessionId,
    val mode: PairingMode,
    val role: PairingRole,
    val stage: PairingStage,
    val expiresAt: Instant?,
    val fingerprint: String?,
    val source: PairingSource?,
    val review: ReviewHandle?,
    val route: Route,
    val remoteCompletionKnown: Boolean,
    val displayHint: String? = null,
    val error: ChatError? = null,
    /** Approved here, and nothing authenticated has been received from the peer yet. */
    val awaitingPeer: Boolean = false,
    /** The peer was heard over the approved relationship. */
    val peerConfirmed: Boolean = false,
    /** The contact exists, so it can only be removed; the pairing can no longer be discarded. */
    val published: Boolean = false,
    /**
     * When the invitation ends as the other phone states it, by that phone's clock. Unsigned and only for
     * showing the time; [expiresAt] is this phone's own limit. Null when it was not said or is not plausible.
     */
    val statedEnd: Instant? = null,
    /** The user has approved and that is being recorded. It may count already, whatever the time. */
    val approvalRecorded: Boolean = false,
)

/** [canFinish] while the recorded approval that explains this trust is still readable. */
data class IncompletePairing(val id: String, val fingerprint: String, val canFinish: Boolean)

class PairingBytes(bytes: ByteArray) {
    init { require(bytes.size in 1..16_384) }
    private val data = bytes.copyOf()
    fun copyBytes(): ByteArray = data.copyOf()
}

/**
 * The square part of a picture that is shown: its middle as fractions of the width and height, and how
 * often its side goes into the shorter side of the picture.
 */
data class PicturePart(val x: Float, val y: Float, val zoom: Float) {
    init { require(x in 0f..1f && y in 0f..1f && zoom >= 1f && zoom.isFinite()) }

    companion object { val Middle = PicturePart(.5f, .5f, 1f) }
}

/** A picture to show and share. [whole] is kept on this device only, for choosing another [part] of it later. */
class AvatarInput(bytes: ByteArray, whole: ByteArray? = null, val part: PicturePart? = null) {
    init {
        require(bytes.size in 1..MAX_BYTES)
        require(whole == null || whole.size in 1..MAX_BYTES)
        require((whole == null) == (part == null))
    }
    private val data = bytes.copyOf()
    private val all = whole?.copyOf()
    fun copyBytes(): ByteArray = data.copyOf()
    fun copyWhole(): ByteArray? = all?.copyOf()

    companion object { const val MAX_BYTES = 8_388_608 }
}

/** What a picture set earlier was made from. [part] is null for one set before parts could be chosen: [picture] is then the original. */
class AvatarSource(val picture: ByteArray, val part: PicturePart?)

data class SendText(
    val requestId: UUID,
    val conversation: ConversationId,
    val text: String,
    val replyTo: MessageId?,
    /** In a group, who wrote [replyTo]: IDs are unique only per sender. */
    val replySender: String? = null,
)

private val NO_PENDING_PAIRINGS: StateFlow<List<SessionId>> = MutableStateFlow(emptyList())
private val NO_LINK_FIXES: StateFlow<List<LinkFix>> = MutableStateFlow(emptyList())

private val NO_GROUPS: StateFlow<List<GroupView>> = MutableStateFlow(emptyList())

interface ChatEngine {
    /** False in a build that does not offer group chats. */
    val groupsAvailable: Boolean get() = false
    val groups: StateFlow<List<GroupView>> get() = NO_GROUPS
    /** Uses the app's own key and setup against its server. Changes nothing. */
    suspend fun checkOwnConnection(): OwnConnection = OwnConnection(false, "This build can't check it.")

    val installation: StateFlow<Installation>
    val preferences: StateFlow<Preferences>
    val conversations: StateFlow<List<ConversationSummary>>
    val diagnostics: StateFlow<Diagnostics>
    fun contact(id: ContactId): Flow<Load<ContactView>>
    fun history(id: ConversationId, window: HistoryWindow): Flow<Load<MessagePage>>
    fun search(query: SearchQuery): Flow<Load<SearchPage>>
    fun pairing(id: SessionId): Flow<Load<PairingView>>
    /** Unfinished pairings that survived a restart and can be resumed. */
    val pendingPairings: StateFlow<List<SessionId>> get() = NO_PENDING_PAIRINGS
    /** Pairings that succeeded and have not been announced; see [Command.AcknowledgePairing]. */
    val confirmedPairings: StateFlow<List<SessionId>> get() = NO_PENDING_PAIRINGS
    /** Links being fixed, and results not yet acknowledged; see [Command.GetLinkCode]. */
    val linkFixes: StateFlow<List<LinkFix>> get() = NO_LINK_FIXES
    /** The bytes of a stored local picture, or null when it cannot be read. */
    suspend fun avatar(ref: AvatarRef): ByteArray? = null
    /** For adjusting a picture set on this device, or null when it cannot be read. */
    suspend fun avatarSource(ref: AvatarRef): AvatarSource? = null
    suspend fun send(action: SendText): Admission<MessageId>
    /** The largest file of this name and type that can be sent now. */
    suspend fun fileAllowance(conversation: ConversationId, name: String, mediaType: String): Admission<FileAllowance> =
        unsupported()
    suspend fun sendFile(action: SendFile): Admission<MessageId> = unsupported()
    /**
     * The stored bytes of a file message, or null when there are none. An ID is unique only per
     * sender: the peer may reuse one of ours, so [direction] is part of the key.
     */
    suspend fun fileBytes(conversation: ConversationId, message: MessageId, direction: Direction): ByteArray? = null
    /** The app's own copy of a message's file, to stream it; null when there is none. */
    suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction): java.io.File? = null
    /**
     * A folder for what the app makes of a message's file to show it sooner. It need not exist. What is in it is
     * never backed up and is deleted together with the file. Null when there is no file.
     */
    suspend fun kept(conversation: ConversationId, message: MessageId, direction: Direction): java.io.File? = null
    suspend fun importPairing(input: PairingBytes, source: PairingSource): Admission<SessionId>
    suspend fun exportPairing(id: SessionId): Admission<PairingBytes>
    suspend fun <T> submit(command: Command<T>): Admission<T>
}

private fun unsupported() = Admission.Rejected(ChatError(ErrorCode.Unsupported, false, NextAction.None))
