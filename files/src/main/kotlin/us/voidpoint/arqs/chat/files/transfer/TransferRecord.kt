package us.voidpoint.arqs.chat.files.transfer

enum class TransferState {
    /** Sender: offer sent, no accept yet. Receiver: offer stored, waiting for the user. */
    Offered,
    /** Receiver: accept sent, the manifest has not arrived. */
    Accepted,
    Active,
    Done,
    Failed,
    Cancelled,
    /** A cancel that arrived before its offer. */
    Tombstone;

    val open: Boolean get() = this == Offered || this == Accepted || this == Active
}

enum class TransferReason { ByUser, ByPeer, Blocked, Declined, TooLarge, Limit, Expired, ResendLimit, Engine, Paused, PacketSize }

data class TransferRecord(
    val key: TransferKey,
    val sending: Boolean,
    val state: TransferState,
    val size: Long,
    /** Source (sending) or destination (receiving) reference in the application's file store. */
    val ref: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val reason: TransferReason? = null,
    val chunkCount: Int = 0,
    val validatedCount: Int = 0,
    val chunkSize: Long = 0,
    val budget: Long = 0,
    /** Chunk frames handed out, across restarts. */
    val chunkSends: Long = 0,
    val engineFailure: EngineFailure? = null,
    /** The file behind [ref] still has to be removed or released. */
    val cleanup: Boolean = false,
)

/** Durable. [put] replaces by key and must be committed when it returns. */
interface TransferStore {
    fun get(key: TransferKey): TransferRecord?
    fun all(): List<TransferRecord>
    fun put(record: TransferRecord)
    fun delete(key: TransferKey)
}

/** Control events go through the durable outbox, so they are not lost once a call returns. */
interface TransferControls {
    /** False for a blocked, removed or disconnected contact: nothing is sent to it. */
    fun peerAllowed(context: String): Boolean
    fun offer(key: TransferKey, size: Long)
    fun accept(key: TransferKey, maxFrame: Long)
    fun cancel(key: TransferKey)
}

fun interface TransferFiles {
    /** Deletes a partial destination, or releases a source permission or copy. Safe to repeat. */
    fun discard(ref: String, sending: Boolean)
}
