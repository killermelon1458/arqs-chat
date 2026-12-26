package us.voidpoint.arqs.chat.files.transfer

import java.util.UUID

/**
 * The transfer state machine (design sections 5 to 7). Only records decide what exists and what is
 * shown. Every record is written before the effect it describes, and [start] repeats effects that a
 * crash may have lost. Engine events are hints; [tick] reads the status of every open transfer.
 */
class TransferCoordinator(
    private val engine: TransferEngine,
    private val store: TransferStore,
    private val controls: TransferControls,
    private val files: TransferFiles,
    /** Largest frame this device accepts and, when sending, produces. */
    private val maxFrame: () -> Long,
    /** Chunks outstanding over all incoming transfers. */
    private val window: () -> Int,
    private val now: () -> Long,
) {
    private class Pace(var at: Long, var attempts: Int)

    private val nudges = HashMap<TransferKey, Pace>()
    private val replies = HashMap<Pair<TransferKey, FrameKind>, Pace>()
    private val chunkRepeats = HashMap<Pair<TransferKey, Int>, Int>()
    /** [target] is the validated count once everything asked for has arrived; [next] the first index not asked. */
    private class Asked(val target: Int, val next: Int, var sent: Boolean = false)

    private val requested = HashMap<TransferKey, Asked>()
    private val refusals = HashMap<String, ArrayDeque<Long>>()

    /** When file data last arrived or a request to the server last failed. */
    private var heardAt = 0L
    /** How long nothing must be heard before chunks count as lost. */
    private var quiet = FIRST_BACKOFF_MS

    /** Runs restore work, removes leftovers and re-sends what a crash may have lost. */
    @Synchronized
    fun start() {
        while (engine.work() && engine.transfers().any { engine.status(it)?.restoring == true }) Unit
        dropOrphans()
        for (record in store.all()) {
            if (record.cleanup) clean(record)
            if (!record.state.open || !controls.peerAllowed(record.key.context)) continue
            when {
                record.sending && record.state == TransferState.Offered -> controls.offer(record.key, record.size)
                !record.sending && record.state == TransferState.Accepted -> controls.accept(record.key, maxFrame())
                record.state == TransferState.Active -> resumeActive(record)
            }
        }
    }

    private fun resumeActive(record: TransferRecord) {
        val status = engine.status(record.key)
        when {
            status != null -> engine.retry(record.key)
            record.sending -> startEngine(record, record.chunkSize, record.budget)
            else -> {
                // The engine lost the transfer: ask the sender for the manifest again.
                store.put(record.copy(state = TransferState.Accepted, validatedCount = 0, updatedAt = now()))
                controls.accept(record.key, maxFrame())
            }
        }
    }

    // User actions.

    @Synchronized
    fun send(context: String, transferId: UUID, sourceRef: String, size: Long): Boolean {
        val key = TransferKey(context, transferId)
        if (store.get(key) != null || !controls.peerAllowed(context)) return false
        store.put(TransferRecord(key, true, TransferState.Offered, size, sourceRef, now(), now()))
        controls.offer(key, size)
        return true
    }

    /** False when the offer is gone or too many incoming transfers are already active. */
    @Synchronized
    fun accept(key: TransferKey, destinationRef: String): Boolean {
        val record = store.get(key) ?: return false
        if (record.sending || record.state != TransferState.Offered || !controls.peerAllowed(key.context)) return false
        val active = store.all().filter { !it.sending && it.state.open && it.state != TransferState.Offered }
        if (active.size >= MAX_ACTIVE || active.count { it.key.context == key.context } >= MAX_ACTIVE_PER_CONTACT) return false
        store.put(record.copy(state = TransferState.Accepted, ref = destinationRef, updatedAt = now()))
        controls.accept(key, maxFrame())
        return true
    }

    /** Ends an outgoing transfer cut for a packet size the server refuses, so it can be offered anew. */
    @Synchronized
    fun refuseSize(key: TransferKey): Boolean {
        val record = store.get(key)?.takeIf { it.sending && it.state.open } ?: return false
        finish(record, TransferState.Cancelled, TransferReason.PacketSize)
        if (controls.peerAllowed(key.context)) controls.cancel(key)
        return true
    }

    /** Also used to decline an offer. */
    @Synchronized
    fun cancel(key: TransferKey) {
        val record = store.get(key)?.takeIf { it.state.open } ?: return
        val declined = !record.sending && record.state == TransferState.Offered
        finish(record, TransferState.Cancelled, if (declined) TransferReason.Declined else TransferReason.ByUser)
        if (controls.peerAllowed(key.context)) controls.cancel(key)
    }

    /** After the user freed space: a paused transfer continues from what it has. */
    @Synchronized
    fun resume(key: TransferKey): Boolean {
        val record = store.get(key)?.takeIf { it.state == TransferState.Active } ?: return false
        if (!controls.peerAllowed(key.context) || !engine.resume(key)) return false
        requested.remove(key)
        store.put(record.copy(reason = null, updatedAt = now()))
        tick()
        return true
    }

    /** A new transfer under a new id; the old record stays as history. */
    @Synchronized
    fun retrySend(old: TransferKey, newId: UUID, sourceRef: String): Boolean {
        val record = store.get(old) ?: return false
        if (!record.sending || record.state.open) return false
        return send(old.context, newId, sourceRef, record.size)
    }

    /** Block, removal, identity replacement: cancel both directions and send nothing. */
    @Synchronized
    fun dropContact(context: String) {
        for (record in store.all()) {
            if (record.key.context == context && record.state.open) {
                finish(record, TransferState.Cancelled, TransferReason.Blocked)
            }
        }
    }

    // Peer control events. The caller has already authenticated and admitted the sender.

    @Synchronized
    fun onOffer(context: String, transferId: UUID, size: Long) {
        if (!controls.peerAllowed(context)) return
        val key = TransferKey(context, transferId)
        val existing = store.get(key)
        if (existing != null) {
            // Cancelled here but offered again: our cancel may not have been seen.
            if (!existing.sending && existing.state == TransferState.Cancelled && existing.reason != TransferReason.ByPeer) {
                refuse(key)
            }
            return
        }
        val pending = store.all().filter { !it.sending && it.state == TransferState.Offered }
        if (size < 0 || pending.size >= MAX_OFFERS || pending.count { it.key.context == context } >= MAX_OFFERS_PER_CONTACT) {
            // No record: excess offers must not grow the store.
            refuse(key)
            return
        }
        store.put(TransferRecord(key, false, TransferState.Offered, size, null, now(), now()))
    }

    @Synchronized
    fun onAccept(context: String, transferId: UUID, peerMaxFrame: Long) {
        if (!controls.peerAllowed(context)) return
        val key = TransferKey(context, transferId)
        val record = store.get(key)
        if (record == null || !record.sending) return
        when (record.state) {
            TransferState.Offered -> {
                val budget = minOf(maxFrame(), peerMaxFrame)
                if (budget <= CHUNK_OVERHEAD) return fail(record, TransferReason.TooLarge)
                val active = record.copy(
                    state = TransferState.Active, budget = budget, chunkSize = budget - CHUNK_OVERHEAD, updatedAt = now(),
                )
                store.put(active)
                startEngine(active, active.chunkSize, budget)
            }
            // The receiver lost the manifest; poll() spaces the repeats.
            TransferState.Active, TransferState.Done -> engine.retry(key)
            TransferState.Cancelled, TransferState.Failed -> refuse(key)
            else -> Unit
        }
    }

    @Synchronized
    fun onCancel(context: String, transferId: UUID) {
        val key = TransferKey(context, transferId)
        val record = store.get(key)
        if (record != null) {
            if (record.state.open) finish(record, TransferState.Cancelled, TransferReason.ByPeer)
            // Offering and cancelling in a loop must not grow the store.
            val unaccepted = store.all().filter {
                !it.sending && it.ref == null && it.reason == TransferReason.ByPeer && it.key.context == context
            }
            if (unaccepted.size > MAX_TOMBSTONES) forget(unaccepted.minBy { it.updatedAt }.key)
            return
        }
        val tombstones = store.all().filter { it.state == TransferState.Tombstone && it.key.context == context }
        if (tombstones.size >= MAX_TOMBSTONES) store.delete(tombstones.minBy { it.createdAt }.key)
        store.put(TransferRecord(key, false, TransferState.Tombstone, 0, null, now(), now()))
    }

    // Frames.

    /**
     * True when a transfer began or ended. Progress in between is recorded by [tick], so that each
     * chunk does not cost a pass over every transfer.
     */
    @Synchronized
    fun onFrame(context: String, frame: ByteArray): Boolean {
        if (!controls.peerAllowed(context)) return false
        if (engine.carriesData(frame)) heardAt = now()
        var changed = false
        for (event in engine.receive(context, frame)) {
            val key = when (event) {
                is EngineEvent.Offered -> {
                    onManifest(event.offer)
                    changed = true
                    continue
                }
                is EngineEvent.Changed -> event.key
            }
            val record = store.get(key)?.takeIf { it.state == TransferState.Active } ?: continue
            val status = engine.status(key) ?: continue
            if (status.phase != EnginePhase.Receiving && status.phase != EnginePhase.Repairing) {
                observe(record, status)
                changed = true
            }
        }
        requestChunks()
        return changed
    }

    private fun onManifest(offer: Offer) {
        val record = store.get(offer.key)
        val expected = record != null && !record.sending && record.size == offer.length &&
            (record.state == TransferState.Accepted || record.state == TransferState.Active) &&
            offer.budget <= maxFrame() && engine.status(offer.key) == null
        if (!expected || !engine.accept(offer, record!!.ref!!)) return engine.reject(offer)
        store.put(record.copy(state = TransferState.Active, budget = offer.budget, chunkSize = offer.chunkSize, updatedAt = now()))
    }

    /** The next frame to seal and send to [context], applying the limits on what a peer can cause. */
    @Synchronized
    fun poll(context: String): ByteArray? {
        if (!controls.peerAllowed(context)) return null
        repeat(MAX_POLL_SKIPS) {
            val frame = engine.poll(context) ?: return null
            val key = TransferKey(context, frame.transferId)
            val record = store.get(key)
            if (record != null && (record.state.open || record.state == TransferState.Done) && allowed(record, frame)) {
                if (frame.kind == FrameKind.Request) requested[key]?.sent = true
                return frame.bytes
            }
        }
        return null
    }

    private fun allowed(record: TransferRecord, frame: OutgoingFrame): Boolean = when (frame.kind) {
        FrameKind.Chunk -> {
            val index = record.key to (frame.chunkIndex ?: -1)
            val times = (chunkRepeats[index] ?: 0) + 1
            chunkRepeats[index] = times
            val total = record.chunkSends + 1
            val chunks = engine.status(record.key)?.chunkCount ?: record.chunkCount
            if (times > MAX_SENDS_PER_CHUNK || total > chunks * MAX_SENDS_PER_TRANSFER_FACTOR) {
                fail(record, TransferReason.ResendLimit)
                false
            } else {
                // A first send of a chunk is progress for the sender, so a lost confirmation is asked
                // for again soon after the last one rather than at a backoff that grew meanwhile.
                if (times == 1) nudges.remove(record.key)
                store.put(record.copy(chunkSends = total, updatedAt = if (times == 1) now() else record.updatedAt))
                true
            }
        }
        FrameKind.Manifest, FrameKind.Complete, FrameKind.CompleteAck ->
            due(replies, record.key to frame.kind)
        else -> true
    }

    // Local progress.

    /** Nothing can arrive while the server is unreachable, so silence then says nothing about loss. */
    @Synchronized
    fun linkFailed() {
        heardAt = now()
    }

    /**
     * After the network changed: repeat now what is outstanding instead of waiting out a backoff.
     * Chunks still queued at the server arrive by themselves, so a receiver asks again only if
     * nothing does for [AFTER_CHANGE_MS].
     */
    @Synchronized
    fun nudgeNow() {
        for (pace in nudges.values) {
            pace.at = now() - MAX_BACKOFF_MS
            pace.attempts = 1
        }
        heardAt = now()
        quiet = AFTER_CHANGE_MS
        tick()
    }

    /** Call after work, frames and on a timer. */
    @Synchronized
    fun tick() {
        dropOrphans()
        for (record in store.all()) {
            if (record.state == TransferState.Tombstone || (!record.state.open && !record.cleanup)) {
                if (now() - record.updatedAt >= RETENTION_MS) forget(record.key)
                continue
            }
            if (!record.state.open) continue
            val status = if (record.state == TransferState.Active) engine.status(record.key) else null
            val current = if (status != null) observe(record, status) else record
            if (current.state.open && now() - current.updatedAt >= EXPIRY_MS) {
                fail(current, TransferReason.Expired)
            }
        }
        requestChunks()
        nudge()
    }

    private fun observe(record: TransferRecord, status: EngineStatus): TransferRecord {
        if (status.restoring) return record
        // A sender has its answer with COMPLETE; the receiver only once it verified the whole file.
        val done = if (record.sending) status.phase == EnginePhase.SentComplete || status.phase == EnginePhase.Confirmed else
            status.phase == EnginePhase.Verified || status.phase == EnginePhase.Confirmed
        val progressed = status.validatedCount > record.validatedCount
        val reason = if (status.paused) TransferReason.Paused else null
        val next = record.copy(
            chunkCount = status.chunkCount,
            validatedCount = status.validatedCount,
            reason = reason,
            updatedAt = if (progressed) now() else record.updatedAt,
        )
        if (next != record) store.put(next)
        if (progressed) nudges.remove(record.key)
        return when {
            done -> finish(next, TransferState.Done, null)
            status.phase == EnginePhase.Failed || status.phase == EnginePhase.Abandoned -> {
                val failed = next.copy(engineFailure = status.failure)
                fail(failed, TransferReason.Engine)
                failed.copy(state = TransferState.Failed)
            }
            else -> next
        }
    }

    /** Shares the window: asks for more once half of a share has arrived. */
    private fun requestChunks() {
        val receiving = store.all()
            .filter { !it.sending && it.state == TransferState.Active && it.reason != TransferReason.Paused }
            .filter { controls.peerAllowed(it.key.context) }
            .sortedBy { it.createdAt }
        requested.keys.retainAll(receiving.map { it.key }.toSet())
        if (receiving.isEmpty()) return
        val total = window()
        val share = maxOf(1, total / receiving.size)
        for (record in receiving) {
            val status = engine.status(record.key) ?: continue
            if (status.restoring || status.phase != EnginePhase.Receiving && status.phase != EnginePhase.Repairing) continue
            val asked = requested[record.key]
            // A new selection would replace one that has not left yet.
            if (asked?.sent == false) continue
            val outstanding = maxOf(0, (asked?.target ?: 0) - status.validatedCount)
            if (outstanding > share / 2) continue
            val others = receiving.filter { it.key != record.key }
                .sumOf { maxOf(0, (requested[it.key]?.target ?: 0) - it.validatedCount) }
            val ask = minOf(share, total - others) - outstanding
            if (ask <= 0) continue
            val got = engine.requestMissing(record.key, asked?.next ?: 0, ask)
            // Nothing left past the last request: what is still missing is re-asked after a timeout.
            if (got.isEmpty()) continue
            requested[record.key] = Asked(status.validatedCount + outstanding + got.size, got.last() + 1)
        }
    }

    /** Nothing moves by itself after a lost frame: repeat what is outstanding, with backoff. */
    private fun nudge() {
        for (record in store.all()) {
            if (!record.state.open || record.state == TransferState.Offered || !controls.peerAllowed(record.key.context)) continue
            val pace = nudges.getOrPut(record.key) { Pace(now(), 1) }
            if (now() - pace.at < backoff(pace.attempts)) continue
            // Asking again for chunks the server still holds only queues them twice, and the sender
            // gives up after too many repeats. So silence, not slowness, calls for it.
            if (!record.sending && record.state == TransferState.Active) {
                if (now() - heardAt < quiet) continue
                quiet = FIRST_BACKOFF_MS
            }
            pace.at = now()
            pace.attempts++
            when {
                record.state == TransferState.Accepted -> controls.accept(record.key, maxFrame())
                record.sending -> engine.retry(record.key)
                // Forget what was asked, so the next pass selects the holes again.
                else -> requested.remove(record.key)
            }
        }
        requestChunks()
    }

    private fun startEngine(record: TransferRecord, chunkSize: Long, budget: Long) {
        val started = engine.send(record.key.context, record.key.transferId, record.ref!!, chunkSize, budget)
        if (started == null) fail(record, TransferReason.Engine)
    }

    private fun fail(record: TransferRecord, reason: TransferReason) {
        finish(record, TransferState.Failed, reason)
        if (controls.peerAllowed(record.key.context)) controls.cancel(record.key)
    }

    /** Terminal state first, then the engine and the file, so that a crash leaves work to repeat. */
    private fun finish(record: TransferRecord, state: TransferState, reason: TransferReason?): TransferRecord {
        // A sender's source is released however it ends; a received file is kept only when done.
        val discard = record.ref != null && (record.sending || state != TransferState.Done)
        val ended = record.copy(state = state, reason = reason, updatedAt = now(), cleanup = discard)
        store.put(ended)
        requested.remove(record.key)
        nudges.remove(record.key)
        if (state != TransferState.Done) engine.cancel(record.key)
        if (discard) clean(ended)
        return ended
    }

    private fun clean(record: TransferRecord) {
        files.discard(record.ref!!, record.sending)
        store.put(record.copy(cleanup = false))
    }

    private fun dropOrphans() {
        for (key in engine.transfers()) {
            if (store.get(key) == null) {
                engine.cancel(key)
                engine.purge(key)
            }
        }
    }

    private fun forget(key: TransferKey) {
        engine.purge(key)
        store.delete(key)
        chunkRepeats.keys.removeAll { it.first == key }
        replies.keys.removeAll { it.first == key }
    }

    private fun refuse(key: TransferKey) {
        val times = refusals.getOrPut(key.context) { ArrayDeque() }
        while (times.isNotEmpty() && now() - times.first() >= 60_000) times.removeFirst()
        if (times.size >= REFUSALS_PER_MINUTE) return
        times.addLast(now())
        controls.cancel(key)
    }

    private fun <K> due(paces: HashMap<K, Pace>, key: K): Boolean {
        val pace = paces[key]
        if (pace == null) {
            paces[key] = Pace(now(), 1)
            return true
        }
        if (now() - pace.at < backoff(pace.attempts)) return false
        pace.at = now()
        pace.attempts++
        return true
    }

    private fun backoff(attempts: Int): Long = minOf(MAX_BACKOFF_MS, FIRST_BACKOFF_MS shl minOf(attempts - 1, 10))

    companion object {
        const val CHUNK_OVERHEAD = 36L
        const val MAX_OFFERS_PER_CONTACT = 20
        const val MAX_OFFERS = 100
        const val MAX_ACTIVE_PER_CONTACT = 4
        const val MAX_ACTIVE = 8
        const val MAX_TOMBSTONES = 100
        const val MAX_SENDS_PER_CHUNK = 8
        /** The first send and at most twice the chunk count in resends. */
        const val MAX_SENDS_PER_TRANSFER_FACTOR = 3L
        const val REFUSALS_PER_MINUTE = 10
        const val FIRST_BACKOFF_MS = 30_000L
        const val AFTER_CHANGE_MS = 10_000L
        const val MAX_BACKOFF_MS = 3_600_000L
        const val EXPIRY_MS = 7L * 24 * 3600 * 1000
        const val RETENTION_MS = EXPIRY_MS
        private const val MAX_POLL_SKIPS = 64
    }
}
