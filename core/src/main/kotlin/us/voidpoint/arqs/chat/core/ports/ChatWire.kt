package us.voidpoint.arqs.chat.core.ports

import java.time.Instant
import java.util.UUID

sealed interface ChatContent {
    data class Text(val text: String, val replyTo: UUID?) : ChatContent
    data class Receipt(val forMessageId: UUID, val kind: Kind) : ChatContent {
        enum class Kind { Delivered, Read }
    }
    data class Profile(val revision: Long, val displayName: String, val features: List<String> = emptyList()) :
        ChatContent

    /** The features of a sender that has no name to publish. */
    data class Features(val features: List<String>) : ChatContent

    /** A file too large for one packet is announced; nothing is sent until the recipient accepts. */
    data class FileOffer(
        val transferId: UUID, val name: String, val mediaType: String, val size: Long,
        /** The group message the file belongs to; null for the direct chat. The two never mix. */
        val group: GroupFile? = null,
    ) : ChatContent

    /** Everyone's copy of a file belongs to the same [messageId], and has a transfer ID of its own. */
    data class GroupFile(val groupId: String, val messageId: UUID)

    /** The recipient wants the offered file and takes frames of at most [maxFrame] bytes. */
    data class FileAccept(val transferId: UUID, val maxFrame: Long) : ChatContent

    /**
     * Either side of a chunked transfer paused it, waits at its resend limit, or goes on. [seq] rises
     * with every change, because messages may arrive out of order. Only sent to "pause1" contacts.
     */
    data class FileFlow(val transferId: UUID, val seq: Long, val state: State) : ChatContent {
        enum class State(val wire: String) { Running("running"), Paused("paused"), Stalled("stalled"),
            /** The sender waits for Wi-Fi. Only sent to "wifi1" contacts. */
            WaitingForWifi("waiting_wifi") }
    }

    /** Either side of a file says it has stopped. */
    data class FileCancel(val transferId: UUID, val reason: Reason) : ChatContent {
        enum class Reason(val wire: String) { NoSpace("no_space"), Quota("quota"), Cancelled("cancelled") }
    }

    // Group protocol 1. The sender of every one of these is the authenticated E2EE identity.

    /** The creator's proposal. [memberNames] are names those members published, unconfirmed here. */
    data class GroupInvite(
        val group: GroupDescriptor, val name: String?, val memberNames: List<MemberName> = emptyList(),
    ) : ChatContent

    data class GroupVote(val group: GroupDescriptor, val decision: Decision) : ChatContent {
        enum class Decision(val wire: String) { Accept("accept"), Decline("decline") }
    }

    /** Removes only its sender from the group; see the state table of the group specification. */
    data class GroupEnd(val groupId: String, val kind: Kind) : ChatContent {
        enum class Kind(val wire: String) { Cancel("cancel"), Leave("leave") }
    }

    data class GroupText(val groupId: String, val text: String, val replyTo: GroupReply?) : ChatContent

    data class GroupReceipt(val groupId: String, val forMessageId: UUID, val kind: Receipt.Kind) : ChatContent

    /**
     * The sender's reaction to the message [messageId] of [author], or with a null [emoji] its removal.
     * [seq] rises with every change the sender makes, so that a late one cannot undo a newer one.
     * [groupId] is set in a group. Only sent to [REACTION_FEATURE] contacts.
     */
    data class Reaction(
        val messageId: UUID, val author: String, val emoji: String?, val seq: Long, val groupId: String? = null,
    ) : ChatContent

    /** A group control event was processed or stored. It is not an approval. */
    data class GroupControlAck(val groupId: String, val forEventId: UUID) : ChatContent
}

data class MemberName(val member: String, val name: String)

/** A reply target inside one group. Message IDs are unique only per sender. */
data class GroupReply(val sender: String, val messageId: UUID)

data class ChatEvent(val id: UUID, val createdAt: Instant, val content: ChatContent)
data class CodecLimits(val maxBytes: Int, val maxDepth: Int) {
    init { require(maxBytes > 0 && maxDepth >= 2) }
}

enum class CodecError { Invalid, Oversize, Unsupported }

sealed interface CodecResult<out T> {
    data class Value<T>(val value: T) : CodecResult<T>
    data class Rejected(val error: CodecError) : CodecResult<Nothing>
}

interface ChatCodec {
    fun encode(event: ChatEvent, limits: CodecLimits): CodecResult<ByteArray>
    fun decode(bytes: ByteArray, limits: CodecLimits): CodecResult<ChatEvent>
}

/** Features this build advertises to its contacts. */
val CHAT_FEATURES: List<String> = listOf("file1", "avatar1", "tacr1", "pause1", "wifi1")

/** Announced by an app that takes files in groups. */
const val GROUP_FILE_FEATURE = "gfile1"

/** Reactions to messages. */
const val REACTION_FEATURE = "react1"

/** Start of every binary application payload; JSON events start with `{`. */
private val FILE_FRAME_MAGIC = byteArrayOf(0, 'A'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte())

fun isFileFrame(payload: ByteArray): Boolean =
    payload.size >= FILE_FRAME_MAGIC.size && FILE_FRAME_MAGIC.indices.all { payload[it] == FILE_FRAME_MAGIC[it] }
