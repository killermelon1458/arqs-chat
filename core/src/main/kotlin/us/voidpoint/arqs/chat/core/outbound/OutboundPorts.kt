package us.voidpoint.arqs.chat.core.outbound

import java.util.UUID

/**
 * Durable state of the outbound workflow. Every other method is called inside [transaction], which
 * commits all writes of [block] or none and may join a caller's transaction.
 */
interface OutboundStore {
    fun <T> transaction(block: () -> T): T

    fun path(conversationId: UUID): PathResult

    /**
     * Read at the last step before [item] is prepared for sending: something decided since it was
     * queued may forbid it.
     */
    fun dispatch(item: OutboundItem): Dispatch = Dispatch.Send

    /** False once the user turned read receipts off. */
    fun sendsReadReceipts(): Boolean = true

    /** The outgoing message to [recipient], or null when absent or deleted. */
    fun message(recipient: String, id: UUID): OutboundMessage?

    /** True when this ID was used towards [recipient] and the message was deleted. */
    fun isDeleted(recipient: String, id: UUID): Boolean

    fun insertMessage(message: OutboundMessage)
    fun updateMessage(message: OutboundMessage)

    fun item(id: String): OutboundItem?
    fun itemByKey(recipient: String, kind: OutboundKind, key: String): OutboundItem?
    fun items(recipient: String, kind: OutboundKind): List<OutboundItem>
    fun insertItem(item: OutboundItem)
    fun updateItem(item: OutboundItem)

    /**
     * IDs of texts and group events to [recipient] under [relationshipId] that were sent, are not
     * confirmed and have repeats left, oldest first.
     */
    fun resendable(
        recipient: String, relationshipId: String, maxRepeats: Int, repeatedBefore: Long, limit: Int,
    ): List<String>

    /** IDs of Pending, Waiting or Sending items due at [nowMs], oldest due first. */
    fun runnable(nowMs: Long, limit: Int): List<String>

    /**
     * The first text to the same person in the same direct chat or group that was written before the
     * message [item] and has not reached the server, or null. Files and unreadable rows never count.
     */
    fun earlierText(item: OutboundItem): String?

    /**
     * Moves an item still due at [nowMs] to [untilMs] after processing it threw. Must work on a
     * row that [item] cannot read.
     */
    fun postpone(itemId: String, nowMs: Long, untilMs: Long)

    /** Packets of an item in ascending [OutboundPacket.number]. */
    fun packets(itemId: String): List<OutboundPacket>
    fun insertPacket(packet: OutboundPacket)
    fun updatePacket(packet: OutboundPacket)

    /** Every [OutboundPacket.rateTimesMs] entry later than [sinceMs], across all items. */
    fun rateTimesSince(sinceMs: Long): List<Long>

    fun pendingReceipts(nowMs: Long, limit: Int): List<ReceiptRequest>
    fun setReceipt(id: String, progress: ReceiptProgress, nextAttemptAtMs: Long?, reason: String?)

    /** Moves a receipt intent from Sending to [progress]; any other state is left alone. */
    fun settleReceipt(recipient: String, intent: ReplyIntent, targetMessageId: UUID, progress: ReceiptProgress)
}

/** [Hold] keeps an item for later; [End] takes it out of all further work. */
enum class Dispatch { Send, Hold, End }

sealed interface SealResult {
    class Sealed(val envelope: ByteArray) : SealResult
    data object Transient : SealResult
    data object Permanent : SealResult
}

/** Seals protected bytes for one relationship. Called outside any store transaction. */
fun interface OutboundSealer {
    fun seal(relationshipId: String, payload: ByteArray): SealResult
}
