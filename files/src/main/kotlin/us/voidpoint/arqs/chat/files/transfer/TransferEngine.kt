package us.voidpoint.arqs.chat.files.transfer

import java.util.UUID

/**
 * What ARQS Chat needs from TACR V1 (`v0.1.0-alpha.2`), as read from its source. The real adapter
 * is separate work; tests use a fake. [context] names the peer relationship on both sides.
 */
data class TransferKey(val context: String, val transferId: UUID)

enum class EnginePhase {
    Preparing, Offered, SentComplete, Receiving, Verifying, Repairing, Verified, Confirmed, Failed, Abandoned;

    val active: Boolean get() = this in setOf(Preparing, Offered, Receiving, Verifying, Repairing)
}

enum class EngineFailure { Resources, SourceChanged, Integrity, Io, Cancelled, Timeout, Other }

data class EngineStatus(
    val key: TransferKey,
    val sending: Boolean,
    val phase: EnginePhase,
    val failure: EngineFailure?,
    val length: Long,
    val chunkCount: Int,
    val validatedCount: Int,
    /** Set when the engine stopped on I/O or space; [TransferEngine.resume] tries again. */
    val paused: Boolean,
    /** After a restart, stored bytes are still being checked; only [TransferEngine.work] advances this. */
    val restoring: Boolean,
)

/** An offer that has arrived and was not yet accepted. It does not survive a restart. */
data class Offer(val key: TransferKey, val length: Long, val chunkSize: Long, val budget: Long)

/**
 * Events are hints only. TACR drops the failure and pause events raised inside [TransferEngine.poll],
 * so callers read [TransferEngine.status] for every active transfer and treat that as the truth.
 */
sealed interface EngineEvent {
    data class Offered(val offer: Offer) : EngineEvent
    data class Changed(val key: TransferKey) : EngineEvent
}

enum class FrameKind { Manifest, Chunk, Request, Complete, CompleteAck, Other }

/** [chunkIndex] is set for [FrameKind.Chunk] only; the adapter reads it from the frame. */
class OutgoingFrame(val transferId: UUID, val kind: FrameKind, val chunkIndex: Int?, val bytes: ByteArray)

interface TransferEngine {
    /** Null when refused (limits, unreadable source). */
    fun send(context: String, transferId: UUID, sourceRef: String, chunkSize: Long, budget: Long): TransferKey?
    fun accept(offer: Offer, destinationRef: String): Boolean
    fun reject(offer: Offer)
    fun receive(context: String, frame: ByteArray): List<EngineEvent>
    /** True for a frame that holds file data, as opposed to control. */
    fun carriesData(frame: ByteArray): Boolean
    /** The transfer and the chunks a request frame asks for, or null for any other frame. */
    fun requestedChunks(frame: ByteArray): Pair<UUID, IntArray>? = null
    /** The transfer and kind of a received frame, or null if it is not one. */
    fun frameOf(frame: ByteArray): Pair<UUID, FrameKind>? = null
    /** The next frame to send to [context], or null when there is nothing to send now. */
    fun poll(context: String): OutgoingFrame?
    /**
     * Receiver: asks for up to [limit] missing chunks at index [from] or later (TACR `missing` then
     * `retry` with that selection) and returns their indexes. It replaces a selection that was not
     * polled out yet.
     */
    fun requestMissing(key: TransferKey, from: Int, limit: Int): IntArray
    /** One bounded step of local work; true while more remains. */
    fun work(): Boolean
    /** Nothing moves by itself after a restart or a lost frame: this reasserts what is outstanding. */
    fun retry(key: TransferKey)
    fun resume(key: TransferKey): Boolean
    /** Sends nothing to the peer; telling the peer is the application's job. */
    fun cancel(key: TransferKey)
    fun status(key: TransferKey): EngineStatus?
    fun transfers(): List<TransferKey>
    /** Forgets a finished transfer. */
    fun purge(key: TransferKey)
}
