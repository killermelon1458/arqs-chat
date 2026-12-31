package us.voidpoint.arqs.chat.files.transfer

import java.util.UUID

/** What survives a restart. */
class Disk {
    class Entry(
        val sending: Boolean, val length: Long, val chunkSize: Long, val budget: Long, val count: Int,
        var phase: EnginePhase,
    ) {
        val have = sortedSetOf<Int>()
    }

    val entries = LinkedHashMap<TransferKey, Entry>()
}

/** A small model of TACR's behavior: offers and queued frames are lost on restart. */
class FakeEngine(private val disk: Disk, private val sourceLength: (String) -> Long) : TransferEngine {
    private val queues = HashMap<String, ArrayDeque<OutgoingFrame>>()
    private var restoring = disk.entries.isNotEmpty()

    private fun put(key: TransferKey, kind: FrameKind, index: Int? = null, extra: String = "") {
        val bytes = "$kind|${key.transferId}|${index ?: ""}|$extra".toByteArray()
        queues.getOrPut(key.context) { ArrayDeque() }.addLast(OutgoingFrame(key.transferId, kind, index, bytes))
    }

    private fun manifest(key: TransferKey, e: Disk.Entry) =
        put(key, FrameKind.Manifest, extra = "${e.length},${e.chunkSize},${e.budget}")

    override fun send(context: String, transferId: UUID, sourceRef: String, chunkSize: Long, budget: Long): TransferKey {
        val key = TransferKey(context, transferId)
        val length = sourceLength(sourceRef)
        val count = ((length + chunkSize - 1) / chunkSize).toInt()
        val entry = disk.entries.getOrPut(key) { Disk.Entry(true, length, chunkSize, budget, count, EnginePhase.Offered) }
        manifest(key, entry)
        return key
    }

    override fun accept(offer: Offer, destinationRef: String): Boolean {
        val count = ((offer.length + offer.chunkSize - 1) / offer.chunkSize).toInt()
        disk.entries[offer.key] = Disk.Entry(false, offer.length, offer.chunkSize, offer.budget, count, EnginePhase.Receiving)
        return true
    }

    override fun reject(offer: Offer) = Unit

    override fun carriesData(frame: ByteArray) = String(frame).startsWith("Chunk")

    override fun requestedChunks(frame: ByteArray): Pair<UUID, IntArray>? {
        val parts = String(frame).split('|')
        if (parts[0] != "Request") return null
        return UUID.fromString(parts[1]) to parts[3].split(',').map(String::toInt).toIntArray()
    }

    override fun receive(context: String, frame: ByteArray): List<EngineEvent> {
        val (kindName, id, index, extra) = String(frame).split('|')
        val key = TransferKey(context, UUID.fromString(id))
        val entry = disk.entries[key]
        if (restoring) return emptyList()
        when (FrameKind.valueOf(kindName)) {
            FrameKind.Manifest -> if (entry == null) {
                val (length, chunk, budget) = extra.split(',').map { it.toLong() }
                return listOf(EngineEvent.Offered(Offer(key, length, chunk, budget)))
            } else if (entry.phase == EnginePhase.Verified) put(key, FrameKind.Complete)
            FrameKind.Request -> if (entry != null && entry.sending && entry.phase != EnginePhase.Abandoned) {
                extra.split(',').forEach { put(key, FrameKind.Chunk, it.toInt()) }
            }
            FrameKind.Chunk -> if (entry != null && !entry.sending && entry.phase == EnginePhase.Receiving) {
                entry.have += index.toInt()
                if (entry.have.size == entry.count) {
                    entry.phase = EnginePhase.Verified
                    put(key, FrameKind.Complete)
                }
            }
            FrameKind.Complete -> if (entry != null && entry.sending && entry.phase != EnginePhase.Abandoned) {
                entry.phase = EnginePhase.Confirmed
                put(key, FrameKind.CompleteAck)
            }
            else -> Unit
        }
        return listOf(EngineEvent.Changed(key))
    }

    override fun frameOf(frame: ByteArray): Pair<UUID, FrameKind> {
        val parts = String(frame).split('|')
        return UUID.fromString(parts[1]) to FrameKind.valueOf(parts[0])
    }

    override fun poll(context: String): OutgoingFrame? = queues[context]?.removeFirstOrNull()

    override fun requestMissing(key: TransferKey, from: Int, limit: Int): IntArray {
        val e = disk.entries[key] ?: return IntArray(0)
        val holes = (from until e.count).filter { it !in e.have }.take(limit)
        queues[key.context]?.removeAll { it.transferId == key.transferId && it.kind == FrameKind.Request }
        if (holes.isNotEmpty()) put(key, FrameKind.Request, extra = holes.joinToString(","))
        return holes.toIntArray()
    }

    override fun work(): Boolean {
        restoring = false
        return false
    }

    override fun retry(key: TransferKey) {
        val e = disk.entries[key] ?: return
        if (e.sending && e.phase != EnginePhase.Abandoned) manifest(key, e)
        if (!e.sending && e.phase == EnginePhase.Verified) put(key, FrameKind.Complete)
    }

    var paused = false

    override fun resume(key: TransferKey): Boolean {
        paused = false
        return true
    }

    override fun cancel(key: TransferKey) {
        disk.entries[key]?.phase = EnginePhase.Abandoned
        queues[key.context]?.removeAll { it.transferId == key.transferId }
    }

    override fun status(key: TransferKey): EngineStatus? = disk.entries[key]?.let {
        EngineStatus(key, it.sending, it.phase, null, it.length, it.count, it.have.size, paused, restoring)
    }

    override fun transfers(): List<TransferKey> = disk.entries.keys.toList()

    override fun purge(key: TransferKey) {
        disk.entries.remove(key)
    }
}
