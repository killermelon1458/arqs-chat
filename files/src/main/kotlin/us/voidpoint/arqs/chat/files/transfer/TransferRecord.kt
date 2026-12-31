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

enum class TransferReason {
    ByUser, ByPeer, Blocked, Declined, TooLarge, Limit, Expired, ResendLimit, Engine, Paused, PacketSize,
    /** This user cancelled a send, and the other side turned out to have the whole file already. */
    ArrivedFirst,
}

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
    /** Paused by this user; only this user ends it. */
    val pausedByUser: Boolean = false,
    /** What the other side last said about itself. */
    val peerHold: FlowState = FlowState.Running,
    /** Numbers of the last pause or resume said and heard, so that a late one changes nothing. */
    val flowSeq: Long = 0,
    val peerFlowSeq: Long = 0,
    /**
     * Pauses at the resend limit since the last progress; each waits longer. Once this user has
     * cancelled, the times the peer was told.
     */
    val stalls: Int = 0,
    /** When a transfer paused at the resend limit tries again, or a cancel is said again; or 0. */
    val stalledUntil: Long = 0,
) {
    /** Asked for by the user and waiting for room among the active downloads. */
    val queued: Boolean get() = !sending && state == TransferState.Offered && ref != null

    /** No file data is asked for or sent. */
    val held: Boolean get() = pausedByUser || peerHold != FlowState.Running || stalledUntil != 0L
}

/**
 * What one side tells the other: it goes on, its user paused it, it waits at the resend limit, or
 * its sender waits for Wi-Fi.
 */
enum class FlowState { Running, Paused, Stalled, WaitingForWifi }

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
    fun flow(key: TransferKey, state: FlowState, seq: Long) = Unit
    /** True while no file data should be asked for or sent, as for a transfer that waits for Wi-Fi. */
    fun waiting(key: TransferKey): Boolean = false
    /** False while nothing of this transfer may be sent, as in a group that ended or whose trust is in question. */
    fun mayWrite(key: TransferKey): Boolean = true
    /** What [announce] last recorded for a transfer this side sends, kept across restarts. */
    fun announced(key: TransferKey): Boolean = false
    fun announce(key: TransferKey, waiting: Boolean) = Unit
    /** The chat still shows this transfer, so how it ended is kept. */
    fun shown(key: TransferKey): Boolean = false
}

fun interface TransferFiles {
    /** Deletes a partial destination, or releases a source permission or copy. Safe to repeat. */
    fun discard(ref: String, sending: Boolean)
}
