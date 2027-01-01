package us.voidpoint.arqs.chat.files.transfer

import java.util.UUID
import us.voidpoint.arqs.chat.files.firstQueued
import us.voidpoint.arqs.chat.files.leastQueued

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
    /** Largest frame this device accepts. */
    private val maxFrame: () -> Long,
    /** Chunks outstanding over all incoming transfers. */
    private val window: () -> Int,
    private val now: () -> Long,
    /** Largest frame this device produces. */
    private val maxSendFrame: () -> Long = maxFrame,
) {
    private class Pace(var at: Long, var attempts: Int)

    private val nudges = HashMap<TransferKey, Pace>()
    private val replies = HashMap<Pair<TransferKey, FrameKind>, Pace>()
    private val chunkRepeats = HashMap<Pair<TransferKey, Int>, Int>()
    /** Repeated chunks since the last progress of an outgoing transfer. */
    private val wasted = HashMap<TransferKey, Int>()
    /** Chunks a later request showed to have arrived. */
    private val arrived = HashMap<TransferKey, java.util.BitSet>()
    /** [target] is the validated count once everything asked for has arrived; [next] the first index not asked. */
    private class Asked(val target: Int, val next: Int, var sent: Boolean = false)

    private val requested = HashMap<TransferKey, Asked>()
    private val refusals = HashMap<String, ArrayDeque<Long>>()

    /** When file data last arrived or a request to the server last failed. */
    private var heardAt = 0L
    /** How long nothing must be heard before chunks count as lost. */
    private var quiet = FIRST_BACKOFF_MS
    /**
     * The last read of the inbox found nothing and no file data has arrived since. Only then is
     * what is still missing not simply queued at the server or on its way down.
     */
    private var drained = false
    /** When pieces arrived lately, and how many. */
    private val arrivals = ArrayDeque<Pair<Long, Int>>()

    /** Runs restore work, removes leftovers and re-sends what a crash may have lost. */
    @Synchronized
    fun start() {
        heardAt = now()
        while (engine.work() && engine.transfers().any { engine.status(it)?.restoring == true }) Unit
        dropOrphans()
        tellCancelled()
        for (record in store.all()) {
            if (record.cleanup) clean(record)
            if (!record.state.open || !controls.peerAllowed(record.key.context)) continue
            if (record.flowSeq > 0) controls.flow(record.key, ownFlow(record), record.flowSeq)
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
            // A receiver's holes are asked for by the window, once it knows that they are not queued.
            status != null -> if (!record.held && (record.sending || status.phase != EnginePhase.Receiving &&
                    status.phase != EnginePhase.Repairing)
            ) {
                engine.retry(record.key)
            }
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

    /**
     * False when the offer is gone or the contact may not be received from. When too many incoming
     * transfers are active the file is queued, and [tick] starts it once there is room.
     */
    @Synchronized
    fun accept(key: TransferKey, destinationRef: String): Boolean {
        val record = store.get(key) ?: return false
        if (record.sending || record.state != TransferState.Offered || !controls.peerAllowed(key.context)) return false
        if (record.queued) return true
        if (!room(key.context)) {
            store.put(record.copy(ref = destinationRef, updatedAt = now()))
            return true
        }
        begin(record.copy(ref = destinationRef))
        return true
    }

    private fun room(context: String): Boolean {
        val active = store.all().filter { !it.sending && it.state.open && it.state != TransferState.Offered && !it.held }
        return active.size < MAX_ACTIVE && active.count { it.key.context == context } < MAX_ACTIVE_PER_CONTACT
    }

    private fun begin(record: TransferRecord) {
        store.put(record.copy(state = TransferState.Accepted, updatedAt = now()))
        controls.accept(record.key, maxFrame())
    }

    private fun startQueued() {
        store.all().filter { it.queued }.sortedBy { it.updatedAt }.forEach {
            if (controls.peerAllowed(it.key.context) && !controls.waiting(it.key) && room(it.key.context)) begin(it)
        }
    }

    /** Ends an outgoing transfer cut for a packet size the server refuses. [replaced] when it was offered anew. */
    @Synchronized
    fun refuseSize(key: TransferKey, replaced: Boolean): Boolean {
        val record = store.get(key)?.takeIf { it.sending && it.state.open } ?: return false
        finish(record, TransferState.Cancelled, if (replaced) TransferReason.PacketSize else TransferReason.TooLarge)
        if (controls.peerAllowed(key.context)) controls.cancel(key)
        return true
    }

    /**
     * Also used to decline an offer. Final: this side stops and drops what it was receiving at once,
     * whether or not the peer can be told now.
     */
    @Synchronized
    fun cancel(key: TransferKey) {
        val record = store.get(key)?.takeIf { it.state.open } ?: return
        val declined = !record.sending && record.state == TransferState.Offered && !record.queued
        finish(
            record.copy(stalls = 0, stalledUntil = 0), TransferState.Cancelled,
            if (declined) TransferReason.Declined else TransferReason.ByUser,
        )
        tellCancelled()
    }

    /**
     * Tells the peer of this user's cancels, once something can be sent to it. Nothing confirms that
     * it heard, and the server drops what waits for a week, so it is said a few times, a week apart.
     */
    private fun tellCancelled() {
        for (record in store.all()) {
            if (record.state != TransferState.Cancelled || record.stalls >= CANCEL_TELLS) continue
            if (record.reason != TransferReason.ByUser && record.reason != TransferReason.Declined) continue
            if (now() < record.stalledUntil || !controls.peerAllowed(record.key.context)) continue
            controls.cancel(record.key)
            store.put(record.copy(stalls = record.stalls + 1, stalledUntil = now() + TELL_AGAIN_MS))
        }
    }

    /**
     * The peer still sends about a transfer that ended here without its saying so: it has not heard.
     * A receiver reporting a complete file had it before the cancel reached it.
     */
    private fun answerEnded(context: String, frame: ByteArray) {
        val (id, kind) = engine.frameOf(frame) ?: return
        val key = TransferKey(context, id)
        val record = store.get(key) ?: return
        if (record.state == TransferState.Cancelled && record.sending && kind == FrameKind.Complete) {
            if (record.reason == TransferReason.ByUser) {
                store.put(record.copy(reason = TransferReason.ArrivedFirst, updatedAt = now()))
            }
        } else {
            answerEnded(record)
        }
    }

    private fun answerEnded(record: TransferRecord) {
        if (record.state != TransferState.Cancelled && record.state != TransferState.Failed) return
        if (record.reason != TransferReason.ByPeer && record.reason != TransferReason.ArrivedFirst) refuse(record.key)
    }

    /** Stops asking for and sending file data until [resume]; what arrived is kept. */
    @Synchronized
    fun pause(key: TransferKey): Boolean {
        val record = store.get(key)?.takeIf { it.state == TransferState.Accepted || it.state == TransferState.Active }
            ?: return false
        if (record.pausedByUser) return true
        requested.remove(key)
        nudges.remove(key)
        tell(record.copy(pausedByUser = true, updatedAt = now()))
        return true
    }

    /**
     * Ends this user's pause or a wait at the resend limit. Also continues, after the user freed
     * space, a transfer that the engine stopped.
     */
    @Synchronized
    fun resume(key: TransferKey): Boolean {
        val record = store.get(key)?.takeIf { it.state == TransferState.Accepted || it.state == TransferState.Active }
            ?: return false
        if (!controls.peerAllowed(key.context)) return false
        val engineStopped = record.reason == TransferReason.Paused
        if (!record.pausedByUser && record.stalledUntil == 0L) {
            if (!engineStopped || !engine.resume(key)) return false
        } else if (engineStopped) {
            engine.resume(key)
        }
        freshBudget(key)
        requested.remove(key)
        val next = record.copy(
            pausedByUser = false, stalledUntil = 0, stalls = 0, updatedAt = now(),
            reason = record.reason.takeUnless { it == TransferReason.Paused },
        )
        if (record.pausedByUser || record.stalledUntil != 0L) tell(next) else store.put(next)
        goOn(store.get(key) ?: return true)
        tick()
        return true
    }

    /** The other side paused, waits at its resend limit, or goes on. */
    @Synchronized
    fun onFlow(context: String, transferId: UUID, seq: Long, state: FlowState) {
        if (!controls.peerAllowed(context)) return
        val key = TransferKey(context, transferId)
        val record = store.get(key) ?: return
        if (!record.state.open) return answerEnded(record)
        if (seq <= record.peerFlowSeq) return
        // After a long pause the expiry starts over; other messages from a peer extend nothing.
        val next = record.copy(
            peerHold = state, peerFlowSeq = seq,
            updatedAt = if (record.peerHold == FlowState.Paused || record.peerHold == FlowState.WaitingForWifi) now()
            else record.updatedAt,
        )
        store.put(next)
        requested.remove(key)
        nudges.remove(key)
        // The resend budget stays: a peer must not be able to refill it by saying that it goes on.
        if (!next.held) {
            goOn(next)
            tick()
        }
    }

    /** Repeats what is outstanding after a pause, and soon again should the peer have missed it. */
    private fun goOn(record: TransferRecord) {
        if (record.held) return
        nudges[record.key] = Pace(now() - FIRST_BACKOFF_MS + AFTER_CHANGE_MS, 1)
        quiet = AFTER_CHANGE_MS
        heardAt = now()
        when (record.state) {
            TransferState.Accepted -> controls.accept(record.key, maxFrame())
            TransferState.Active -> resumeActive(record)
            else -> Unit
        }
    }

    private fun ownFlow(record: TransferRecord) = when {
        record.pausedByUser -> FlowState.Paused
        record.stalledUntil != 0L -> FlowState.Stalled
        record.sending && controls.waiting(record.key) -> FlowState.WaitingForWifi
        else -> FlowState.Running
    }

    /** Stores [record] and tells the peer what it now says about this side. */
    private fun tell(record: TransferRecord) {
        val next = record.copy(flowSeq = record.flowSeq + 1)
        store.put(next)
        if (controls.peerAllowed(next.key.context)) controls.flow(next.key, ownFlow(next), next.flowSeq)
    }

    private fun freshBudget(key: TransferKey) {
        wasted.remove(key)
        chunkRepeats.keys.removeAll { it.first == key }
    }

    /** At the resend limit: wait, longer each time without progress, and then try again. */
    private fun stall(record: TransferRecord) {
        val times = record.stalls + 1
        val wait = minOf(MAX_STALL_MS, FIRST_STALL_MS shl minOf(times - 1, 10))
        tell(record.copy(stalls = times, stalledUntil = now() + wait))
    }

    /**
     * A request lists every missing chunk between its first and last index, so a sent chunk in one of
     * its gaps has arrived. Each chunk counts once, which bounds what a dishonest peer can claim.
     */
    private fun noteArrivals(context: String, frame: ByteArray) {
        val (id, asked) = engine.requestedChunks(frame) ?: return
        val key = TransferKey(context, id)
        val record = store.get(key)?.takeIf { it.sending && it.state == TransferState.Active } ?: return
        val seen = arrived.getOrPut(key) { java.util.BitSet() }
        var progressed = false
        for (i in 1 until asked.size) {
            for (index in asked[i - 1] + 1 until asked[i]) {
                if (index < record.chunkSends && !seen[index]) {
                    seen.set(index)
                    progressed = true
                }
            }
        }
        if (!progressed) return
        freshBudget(key)
        val next = record.copy(stalls = 0, stalledUntil = 0, updatedAt = now())
        if (record.stalledUntil != 0L) tell(next) else store.put(next)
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

    /** Says no to an offer that is not kept. Nothing is recorded. */
    @Synchronized
    fun refuseOffer(context: String, transferId: UUID) {
        val key = TransferKey(context, transferId)
        if (controls.peerAllowed(context) && store.get(key) == null) refuse(key)
    }

    @Synchronized
    fun onAccept(context: String, transferId: UUID, peerMaxFrame: Long) {
        if (!controls.peerAllowed(context)) return
        val key = TransferKey(context, transferId)
        val record = store.get(key)
        if (record == null || !record.sending) return
        when (record.state) {
            TransferState.Offered -> {
                val budget = minOf(maxSendFrame(), peerMaxFrame)
                if (budget <= CHUNK_OVERHEAD) return fail(record, TransferReason.TooLarge)
                val active = record.copy(
                    state = TransferState.Active, budget = budget, chunkSize = budget - CHUNK_OVERHEAD, updatedAt = now(),
                )
                store.put(active)
                startEngine(active, active.chunkSize, budget)
                // Said again: the other side may have had this before the offer it belongs to.
                if (controls.waiting(key)) tell(store.get(key)!!)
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
                !it.sending && it.ref == null && it.reason == TransferReason.ByPeer && it.key.context == context &&
                    !controls.shown(it.key)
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
        if (engine.carriesData(frame)) {
            heardAt = now()
            drained = false
        }
        answerEnded(context, frame)
        noteArrivals(context, frame)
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
        // Nothing has been asked for yet, so the first request need not wait for an empty inbox.
        requested[offer.key] = Asked(0, 0, sent = true)
    }

    /** The next frame to seal and send to [context], applying the limits on what a peer can cause. */
    @Synchronized
    fun poll(context: String): ByteArray? {
        if (!controls.peerAllowed(context)) return null
        repeat(MAX_POLL_SKIPS) {
            val frame = engine.poll(context) ?: return null
            val key = TransferKey(context, frame.transferId)
            val record = store.get(key)
            if (record != null && (record.state.open || record.state == TransferState.Done) && controls.mayWrite(key) &&
                allowed(record, frame)
            ) {
                if (frame.kind == FrameKind.Request) requested[key]?.sent = true
                return frame.bytes
            }
        }
        return null
    }

    /** The transfer and kind of a frame that [poll] returned. */
    @Synchronized
    fun frameOf(frame: ByteArray): Pair<UUID, FrameKind>? = engine.frameOf(frame)

    /**
     * Asked again about a frame that was prepared earlier, just before it is sent: a block, cancel or
     * pause since then forbids it.
     */
    @Synchronized
    fun mayStillSend(key: TransferKey, kind: FrameKind): Boolean {
        val record = store.get(key) ?: return false
        if (!record.state.open && record.state != TransferState.Done) return false
        if (!controls.peerAllowed(key.context) || !controls.mayWrite(key)) return false
        return when (kind) {
            FrameKind.Chunk -> !record.held && !(record.sending && controls.waiting(key))
            FrameKind.Request -> !record.held
            else -> true
        }
    }

    private fun allowed(record: TransferRecord, frame: OutgoingFrame): Boolean = when (frame.kind) {
        FrameKind.Chunk -> !record.held && !(record.sending && controls.waiting(record.key)) && chunkAllowed(record, frame.chunkIndex ?: -1)
        FrameKind.Request -> !record.held
        FrameKind.Manifest, FrameKind.Complete, FrameKind.CompleteAck ->
            due(replies, record.key to frame.kind)
        else -> true
    }

    /**
     * Counts a chunk against what the peer may cause. [TransferRecord.chunkSends] is one past the
     * highest index sent; going beyond it is progress, anything else is a repeat.
     */
    private fun chunkAllowed(record: TransferRecord, index: Int): Boolean {
        val key = record.key
        val first = index >= record.chunkSends
        if (first) freshBudget(key)
        val times = (chunkRepeats[key to index] ?: 0) + 1
        val repeats = if (first) 0 else (wasted[key] ?: 0) + 1
        val chunks = engine.status(key)?.chunkCount ?: record.chunkCount
        if (times > MAX_SENDS_PER_CHUNK || repeats > maxOf(MAX_SENDS_PER_CHUNK, chunks * WASTED_SENDS_FACTOR)) {
            stall(record)
            return false
        }
        chunkRepeats[key to index] = times
        wasted[key] = repeats
        if (first) {
            // A lost confirmation is asked for again soon after the last first send, not at a
            // backoff that grew meanwhile.
            nudges.remove(key)
            store.put(record.copy(chunkSends = index + 1L, stalls = 0, updatedAt = now()))
        }
        return true
    }

    // Local progress.

    /** Nothing can arrive while the server is unreachable, so silence then says nothing about loss. */
    @Synchronized
    fun linkFailed() {
        heardAt = now()
        drained = false
    }

    /** A read of the inbox found nothing waiting. */
    @Synchronized
    fun inboxEmpty() {
        drained = true
        requestChunks()
    }

    /**
     * A read of the inbox brought other things, and more may wait. While messages keep coming no read
     * is ever empty, but the server delivers in order: when reads go on without any file data for
     * [FIRST_BACKOFF_MS], none is waiting there either.
     */
    @Synchronized
    fun inboxRead() {
        if (!drained && now() - heardAt >= FIRST_BACKOFF_MS) inboxEmpty()
    }

    /**
     * After the network changed: repeat now what is outstanding instead of waiting out a backoff.
     * Chunks still queued at the server arrive by themselves, so a receiver asks again only once its
     * inbox is empty and nothing has arrived for [AFTER_CHANGE_MS].
     */
    @Synchronized
    fun nudgeNow() {
        for (pace in nudges.values) {
            pace.at = now() - MAX_BACKOFF_MS
            pace.attempts = 1
        }
        heardAt = now()
        drained = false
        quiet = AFTER_CHANGE_MS
        tick()
    }

    /** Call after work, frames and on a timer. */
    @Synchronized
    fun tick() {
        startQueued()
        dropOrphans()
        tellCancelled()
        announceWaits()
        for (record in store.all()) {
            if (record.state == TransferState.Tombstone || (!record.state.open && !record.cleanup)) {
                // Why a shown transfer stopped is kept, so that nothing late can start it again.
                val kept = record.state != TransferState.Done && record.state != TransferState.Tombstone &&
                    controls.shown(record.key)
                if (now() - record.updatedAt >= RETENTION_MS) {
                    if (!kept) forget(record.key)
                    else if (engine.status(record.key) != null) engine.purge(record.key)
                }
                continue
            }
            if (!record.state.open) continue
            if (record.stalledUntil != 0L && !record.pausedByUser &&
                (now() >= record.stalledUntil || record.stalledUntil - now() > MAX_STALL_MS)
            ) {
                freshBudget(record.key)
                val next = record.copy(stalledUntil = 0)
                tell(next)
                goOn(store.get(record.key)!!)
                continue
            }
            val status = if (record.state == TransferState.Active) engine.status(record.key) else null
            val current = if (status != null) observe(record, status) else record
            // A pause lasts until its user ends it.
            val paused = current.pausedByUser || current.peerHold != FlowState.Running || controls.waiting(current.key)
            if (current.state.open && !paused && now() - current.updatedAt >= EXPIRY_MS) {
                fail(current, TransferReason.Expired)
            }
        }
        requestChunks()
        nudge()
    }

    /** Tells the receiver when what this side sends starts or stops waiting for Wi-Fi. */
    private fun announceWaits() {
        for (record in store.all()) {
            if (!record.sending || !record.state.open || !controls.peerAllowed(record.key.context)) continue
            val waiting = controls.waiting(record.key)
            if (waiting == controls.announced(record.key)) continue
            controls.announce(record.key, waiting)
            tell(record)
        }
    }

    private fun observe(record: TransferRecord, status: EngineStatus): TransferRecord {
        if (status.restoring) return record
        // A sender has its answer with COMPLETE; the receiver only once it verified the whole file.
        val done = if (record.sending) status.phase == EnginePhase.SentComplete || status.phase == EnginePhase.Confirmed else
            status.phase == EnginePhase.Verified || status.phase == EnginePhase.Confirmed
        val progressed = status.validatedCount > record.validatedCount
        if (progressed && !record.sending) arrivals.addLast(now() to status.validatedCount - record.validatedCount)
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
            .filter { !it.sending && it.state == TransferState.Active && it.reason != TransferReason.Paused && !it.held }
            .filter { controls.peerAllowed(it.key.context) && !controls.waiting(it.key) }
            .sortedBy { it.createdAt }
        requested.keys.retainAll(receiving.map { it.key }.toSet())
        if (receiving.isEmpty()) return
        // Only what should arrive within a few seconds is queued at the server, so that a message
        // sent meanwhile is not stuck behind a long line of pieces. A faster link asks for more.
        while (arrivals.isNotEmpty() && now() - arrivals.first().first >= QUEUE_MS) arrivals.removeFirst()
        val arrived = arrivals.sumOf { it.second }
        for (record in receiving) {
            val status = engine.status(record.key) ?: continue
            if (status.restoring || status.phase != EnginePhase.Receiving && status.phase != EnginePhase.Repairing) continue
            val asked = requested[record.key]
            // A new selection would replace one that has not left yet.
            if (asked?.sent == false) continue
            // After a restart or a pause, what was asked for before may still be queued.
            if (asked == null && !drained) continue
            // Choosing again after silence asks for many at once: a few lost pieces asked for
            // alone, over and over, would look to the sender like a transfer going nowhere.
            val least = if (asked == null) firstQueued(record.chunkSize) else leastQueued(record.chunkSize)
            val total = us.voidpoint.arqs.chat.core.limits.Meter.ahead?.let { (it / record.chunkSize).toInt().coerceAtLeast(2) }
                ?: minOf(window(), maxOf(least, arrived))
            val share = maxOf(1, total / receiving.size)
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
            if (!record.state.open || record.state == TransferState.Offered || record.held) continue
            if (!controls.peerAllowed(record.key.context) || controls.waiting(record.key)) continue
            val pace = nudges.getOrPut(record.key) { Pace(now(), 1) }
            if (now() - pace.at < backoff(pace.attempts)) continue
            // Asking again for chunks the server still holds only queues them twice, and the sender
            // gives up after too many repeats. So an empty inbox and silence, not slowness, call for it.
            if (!record.sending && record.state == TransferState.Active) {
                if (!drained || now() - heardAt < quiet) continue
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
        freshBudget(key)
        arrived.remove(key)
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
        const val CANCEL_TELLS = 5
        const val TELL_AGAIN_MS = 7L * 24 * 3600 * 1000
        const val MAX_SENDS_PER_CHUNK = 8
        /** Repeats without progress: at most twice the chunk count. */
        const val WASTED_SENDS_FACTOR = 2
        const val FIRST_STALL_MS = 60_000L
        const val MAX_STALL_MS = 3_600_000L
        const val REFUSALS_PER_MINUTE = 10
        /** How far ahead of the link pieces are asked for. */
        const val QUEUE_MS = 8_000L
        const val FIRST_BACKOFF_MS = 30_000L
        const val AFTER_CHANGE_MS = 10_000L
        const val MAX_BACKOFF_MS = 3_600_000L
        const val EXPIRY_MS = 7L * 24 * 3600 * 1000
        const val RETENTION_MS = EXPIRY_MS
        private const val MAX_POLL_SKIPS = 64
    }
}
