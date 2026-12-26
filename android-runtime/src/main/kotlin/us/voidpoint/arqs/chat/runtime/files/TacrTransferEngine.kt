package us.voidpoint.arqs.chat.runtime.files

import tacr.v1.Wire
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import tacr.store.DirectoryStorage
import tacr.store.FileStateStore
import tacr.v1.AcceptResult
import tacr.v1.EngineLimits
import tacr.v1.MessageType
import tacr.v1.PendingOffer
import tacr.v1.Phase
import tacr.v1.Reason
import tacr.v1.SendResult
import tacr.v1.TacrEngine
import tacr.v1.TacrEvent
import tacr.v1.TransferId
import us.voidpoint.arqs.chat.files.transfer.EngineEvent
import us.voidpoint.arqs.chat.files.transfer.EngineFailure
import us.voidpoint.arqs.chat.files.transfer.EnginePhase
import us.voidpoint.arqs.chat.files.transfer.EngineStatus
import us.voidpoint.arqs.chat.files.transfer.FrameKind
import us.voidpoint.arqs.chat.files.transfer.Offer
import us.voidpoint.arqs.chat.files.transfer.OutgoingFrame
import us.voidpoint.arqs.chat.files.transfer.TransferEngine
import us.voidpoint.arqs.chat.files.transfer.TransferKey

/** The pinned TACR engine. [sources] holds what is being sent and [objects] what is being received. */
class TacrTransferEngine(state: File, sources: File, objects: File, maxFrame: Long) : TransferEngine {
    private val engine: TacrEngine
    private val offers = HashMap<TransferKey, PendingOffer>()

    init {
        sources.mkdirs()
        objects.mkdirs()
        engine = TacrEngine.open(
            FileStateStore(state), DirectoryStorage(sources, objects),
            // Free space is checked by the application before it accepts.
            EngineLimits(maxFrameBytes = maxFrame, maxObjectLength = Long.MAX_VALUE / 4, maxReceiveStorageBytes = Long.MAX_VALUE / 4),
        )
    }

    private fun id(uuid: UUID) =
        TransferId(ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array())

    private fun uuid(id: TransferId) = ByteBuffer.wrap(id.toByteArray()).let { UUID(it.long, it.long) }
    private fun tacr(key: TransferKey) = tacr.v1.TransferKey(key.context, id(key.transferId))
    private fun own(key: tacr.v1.TransferKey) = TransferKey(key.context, uuid(key.transferId))

    override fun send(context: String, transferId: UUID, sourceRef: String, chunkSize: Long, budget: Long): TransferKey? =
        (engine.send(context, sourceRef, chunkSize, budget, transferId = id(transferId)) as? SendResult.Created)?.let { own(it.key) }

    override fun accept(offer: Offer, destinationRef: String): Boolean {
        val pending = offers.remove(offer.key) ?: return false
        return engine.accept(pending, destinationRef, requestMissing = false) is AcceptResult.Accepted
    }

    override fun reject(offer: Offer) {
        offers.remove(offer.key)?.let { engine.reject(it) }
    }

    override fun receive(context: String, frame: ByteArray): List<EngineEvent> =
        engine.receive(context, frame).events.map { event ->
            if (event is TacrEvent.OfferReceived) {
                val key = own(event.offer.key)
                offers[key] = event.offer
                val manifest = event.offer.manifest
                EngineEvent.Offered(Offer(key, manifest.length, manifest.chunkSize, manifest.budget))
            } else {
                EngineEvent.Changed(own(event.key))
            }
        }

    override fun carriesData(frame: ByteArray): Boolean =
        (Wire.decode(frame, Wire.MAX_WIRE_FRAME) as? Wire.Result.Ok)?.frame?.type == MessageType.DATA

    override fun requestedChunks(frame: ByteArray): Pair<UUID, IntArray>? {
        val decoded = (Wire.decode(frame, Wire.MAX_WIRE_FRAME) as? Wire.Result.Ok)?.frame ?: return null
        if (decoded.type != MessageType.REQUEST_DATA) return null
        // One bit per chunk, lowest bit first, after the header.
        val asked = java.util.BitSet.valueOf(ByteBuffer.wrap(frame, Wire.HEADER, decoded.payloadLength))
        return uuid(decoded.transferId) to asked.stream().toArray()
    }

    override fun frameOf(frame: ByteArray): Pair<UUID, FrameKind>? {
        val decoded = (Wire.decode(frame, Wire.MAX_WIRE_FRAME) as? Wire.Result.Ok)?.frame ?: return null
        return uuid(decoded.transferId) to kindOf(decoded.type)
    }

    private fun kindOf(type: MessageType) = when (type) {
        MessageType.MANIFEST -> FrameKind.Manifest
        MessageType.DATA -> FrameKind.Chunk
        MessageType.REQUEST_DATA -> FrameKind.Request
        MessageType.COMPLETE -> FrameKind.Complete
        MessageType.COMPLETE_ACK -> FrameKind.CompleteAck
        else -> FrameKind.Other
    }

    override fun poll(context: String): OutgoingFrame? {
        val out = engine.poll(context) ?: return null
        val kind = kindOf(out.type)
        val index = if (kind == FrameKind.Chunk) ByteBuffer.wrap(out.frame, DATA_INDEX_OFFSET, 4).int else null
        return OutgoingFrame(uuid(out.key.transferId), kind, index, out.frame)
    }

    override fun requestMissing(key: TransferKey, from: Int, limit: Int): IntArray {
        val indexes = engine.missing(tacr(key), from, limit)
        if (indexes.isNotEmpty()) engine.retry(tacr(key), indexes.toList())
        return indexes
    }

    override fun work(): Boolean = engine.work().moreWork

    override fun retry(key: TransferKey) {
        engine.retry(tacr(key))
    }

    override fun resume(key: TransferKey): Boolean = engine.resume(tacr(key))

    override fun cancel(key: TransferKey) {
        offers.remove(key)?.let { engine.reject(it) }
        engine.cancel(tacr(key))
    }

    override fun status(key: TransferKey): EngineStatus? {
        val status = engine.status(tacr(key)) ?: return null
        val phase = when (status.phase) {
            Phase.PREPARING -> EnginePhase.Preparing
            Phase.OFFERED -> EnginePhase.Offered
            Phase.SENT_COMPLETE -> EnginePhase.SentComplete
            Phase.RECEIVING -> EnginePhase.Receiving
            Phase.VERIFY_NORMAL, Phase.VERIFY_REPAIR -> EnginePhase.Verifying
            Phase.WAIT_RECOVERY, Phase.SCAN_RECOVERY, Phase.REPAIR -> EnginePhase.Repairing
            Phase.VERIFIED, Phase.VERIFIED_UNCONFIRMED_EXPIRED -> EnginePhase.Verified
            Phase.CONFIRMED -> EnginePhase.Confirmed
            Phase.FAILED -> EnginePhase.Failed
            Phase.ABANDONED -> EnginePhase.Abandoned
        }
        val failure = status.reason?.let {
            when (it) {
                Reason.RESOURCES -> EngineFailure.Resources
                Reason.SOURCE_CHANGED -> EngineFailure.SourceChanged
                Reason.INTEGRITY_INCONSISTENCY -> EngineFailure.Integrity
                Reason.IO, Reason.FATAL_IO -> EngineFailure.Io
                Reason.CANCELLED -> EngineFailure.Cancelled
                Reason.TIMEOUT -> EngineFailure.Timeout
                else -> EngineFailure.Other
            }
        }
        return EngineStatus(
            key, status.role == tacr.v1.Role.SENDER, phase, failure, status.length, status.chunkCount,
            status.validatedCount, status.paused != null, status.restoring,
        )
    }

    override fun transfers(): List<TransferKey> = engine.transfers().map(::own)

    override fun purge(key: TransferKey) {
        engine.purge(tacr(key))
    }

    private companion object {
        /** DATA frames carry their chunk index right after the 28 byte header. */
        const val DATA_INDEX_OFFSET = 28
    }
}
