package us.voidpoint.arqs.chat.runtime.acceptance

import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.QuarantineEntity
import us.voidpoint.arqs.chat.runtime.storage.QuarantineState
import us.voidpoint.arqs.chat.runtime.storage.StorageLimits
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Deferred and held custody, and messages lost from it that were not acknowledged by the user.
 * Counts include unauthenticated input and say nothing about who sent it.
 */
data class DeferredStatus(val pending: Int = 0, val expired: Int = 0, val refused: Int = 0) {
    /** Names the losses counted here, for [DeferredLedger.acknowledgeLosses]. Not part of equality. */
    var mark: Long = 0
        internal set

    internal fun alsoPending(more: Int) = copy(pending = pending + more).also { it.mark = mark }
}

private const val ENDPOINT_BYTES = 32

private fun endpoints(route: PacketRoute): ByteArray = ByteBuffer.allocate(ENDPOINT_BYTES)
    .putLong(route.from.mostSignificantBits).putLong(route.from.leastSignificantBits)
    .putLong(route.to.mostSignificantBits).putLong(route.to.leastSignificantBits)
    .array()

/** The endpoints at the start of [blob]. */
private fun decodeEndpoints(blob: ByteArray): PacketRoute {
    val buffer = ByteBuffer.wrap(blob)
    return PacketRoute(UUID(buffer.long, buffer.long), UUID(buffer.long, buffer.long))
}

/** How long held ciphertext of a paired but unpublished peer is kept. */
internal const val HELD_RETENTION_MS = 7L * 24 * 3600 * 1000

/**
 * App custody of authenticated envelopes from a paired peer whose contact is not published yet, kept
 * after the server copy is released. A row is the packet endpoints followed by the sealed bytes. It
 * is bounded per relationship and in total by [StorageLimits], lives [HELD_RETENTION_MS], and is
 * deleted once accepted or dropped; a drop is recorded in the [DeferredLedger]. Acceptance marks
 * the row [QuarantineState.Consumed] in its own transaction, so a row whose removal then fails is
 * never counted as lost.
 */
internal class HeldCustody(
    private val store: ChatStore,
    private val ledger: DeferredLedger,
    private val nowMs: () -> Long,
) {
    class Held(val envelope: ByteArray, val route: PacketRoute)

    /** True once the bytes are durably held; false if a bound refuses them. */
    fun add(digest: String, envelope: ByteArray, route: PacketRoute, relationshipId: String): Boolean =
        store.inTransaction {
            val blob = endpoints(route) + envelope
            val now = nowMs()
            store.addHeld(
                QuarantineEntity(
                    id = id(digest), envelope = blob, sizeBytes = blob.size, contactId = null,
                    relationshipId = relationshipId, receivedAtMs = now, deadlineMs = now + HELD_RETENTION_MS,
                    state = QuarantineState.Pending, terminal = false, processedAtMs = null, lastError = null,
                ),
            )
        }

    /** Digests with a row, oldest first. */
    fun digests(): List<String> =
        store.transportDao().heldQuarantine().map { it.id.removePrefix(StorageLimits.HELD_PREFIX) }

    fun load(digest: String): Held? = store.transportDao().quarantine(id(digest))?.let {
        Held(it.envelope.copyOfRange(ENDPOINT_BYTES, it.envelope.size), decodeEndpoints(it.envelope))
    }

    fun holds(digest: String): Boolean = store.transportDao().quarantine(id(digest)) != null

    fun isAccepted(digest: String): Boolean =
        store.transportDao().quarantine(id(digest))?.state == QuarantineState.Consumed

    /** Call inside the acceptance transaction; does nothing if these bytes are not held. */
    fun accepted(digest: String) {
        val row = store.transportDao().quarantine(id(digest)) ?: return
        if (row.state == QuarantineState.Consumed) return
        store.transportDao().updateQuarantine(
            row.copy(state = QuarantineState.Consumed, terminal = true, processedAtMs = nowMs()),
        )
    }

    /** Accepted: nothing left to keep. */
    fun release(digest: String) = store.inTransaction { delete(digest) }

    /** Dropped unaccepted: the loss and the removal commit together. */
    fun drop(digest: String, state: QuarantineState) = store.inTransaction {
        if (!isAccepted(digest)) ledger.lost(digest, state)
        delete(digest)
    }

    fun expire() {
        val now = nowMs()
        for (row in store.transportDao().heldQuarantine()) {
            val digest = row.id.removePrefix(StorageLimits.HELD_PREFIX)
            // Accepted rows are only awaiting removal.
            if (row.deadlineMs <= now && !isAccepted(digest)) drop(digest, QuarantineState.Expired)
        }
    }

    private fun delete(digest: String) {
        store.removeReleasedQuarantine(listOf(id(digest)))
    }

    private fun id(digest: String) = StorageLimits.HELD_PREFIX + digest
}

/**
 * Metadata for the engine's deferred custody, kept in the app's quarantine table. A row holds no
 * ciphertext: its ID is the envelope digest and its blob the packet endpoints, which the engine does
 * not keep. Rows are bounded by the table quota; the oldest settled rows fold into one counter row.
 *
 * Every loss is numbered, and for a lost row `processedAtMs` holds that number instead of a time,
 * so that an acknowledgement covers exactly the losses that were shown, whatever the clock does.
 */
internal class DeferredLedger(private val store: ChatStore, private val nowMs: () -> Long) {

    fun held(digest: String, route: PacketRoute) = store.inTransaction {
        val row = find(digest)
        if (row == null) {
            insert(digest, endpoints(route), QuarantineState.Pending)
        } else if (row.state != QuarantineState.Consumed) {
            // First endpoints win: a later copy from elsewhere must not rebind custody.
            val blob = if (decode(row.envelope) == null) endpoints(route) else row.envelope
            update(row.copy(envelope = blob, sizeBytes = blob.size), QuarantineState.Pending)
        }
    }

    /** Counted once: a settled or already counted row is left alone. */
    fun refused(digest: String) = store.inTransaction {
        val row = find(digest)
        if (row == null) {
            insert(digest, UNKNOWN, QuarantineState.Rejected)
        } else if (row.state == QuarantineState.Pending) {
            update(row, QuarantineState.Rejected)
        }
    }

    fun refusedIfHeld(digest: String) = store.inTransaction {
        find(digest)?.takeIf { it.state == QuarantineState.Pending }?.let { update(it, QuarantineState.Rejected) }
    }

    /** A held envelope was dropped. Counted unless this digest already is a loss. */
    fun lost(digest: String, state: QuarantineState) = store.inTransaction {
        val row = find(digest)
        if (row == null) {
            insert(digest, UNKNOWN, state)
        } else if (row.state !in LOSSES) {
            update(row, state)
        }
    }

    /** Accepted or acknowledged: never reported, and dropped once the engine has released the entry. */
    fun consumed(digest: String) = store.inTransaction {
        find(digest)?.let { update(it, QuarantineState.Consumed) }
    }

    fun route(digest: String): PacketRoute? = find(digest)?.let { decode(it.envelope) }

    /** [live] are the digests the engine still holds. A pending row that left custody was lost. */
    fun reconcile(live: List<String>) {
        store.inTransaction {
            val held = live.mapTo(HashSet()) { PREFIX + it }
            for (row in rows()) {
                if (row.id in held) {
                    // Pins the row: evicting it would let a later pass count the entry again.
                    if (row.lastError != HELD) store.transportDao().updateQuarantine(row.copy(lastError = HELD))
                    continue
                }
                val released = row.copy(lastError = null)
                when (row.state) {
                    QuarantineState.Pending -> update(released, QuarantineState.Expired)
                    QuarantineState.Consumed -> store.removeReleasedQuarantine(listOf(row.id))
                    else -> if (row.lastError != null) store.transportDao().updateQuarantine(released)
                }
            }
        }
        // Custody taken without a row (interrupted before recording): endpoints stay unknown. A
        // separate transaction, so that a failure here keeps the losses marked above.
        store.inTransaction {
            for (digest in live) if (find(digest) == null) insert(digest, UNKNOWN, QuarantineState.Pending)
        }
    }

    fun status(): DeferredStatus = store.inTransaction {
        val rows = rows()
        val folded = folded()
        val losses = rows.filter { it.state in LOSSES }
        DeferredStatus(
            pending = rows.count { it.state == QuarantineState.Pending },
            expired = folded.expired + losses.count { it.state == QuarantineState.Expired },
            refused = folded.refused + losses.count { it.state == QuarantineState.Rejected },
        ).also { status -> status.mark = maxOf(folded.newest, losses.maxOfOrNull { number(it) } ?: 0) }
    }

    /**
     * Clears the losses counted when [DeferredStatus.mark] was [through]. Later ones stay. Rows are
     * kept as settled; [reconcile] drops those whose entry has left custody.
     */
    fun acknowledgeLosses(through: Long = Long.MAX_VALUE) = store.inTransaction {
        // Folded losses cannot be told apart, so they stay if any of them came later.
        val folded = folded()
        if (folded.newest <= through) save(folded.copy(expired = 0, refused = 0))
        for (row in rows().filter { it.state in LOSSES && number(it) <= through }) {
            update(row, QuarantineState.Consumed)
        }
    }

    private fun rows(): List<QuarantineEntity> =
        store.transportDao().deferredQuarantine().filter { it.id != OVERFLOW }

    private fun find(digest: String): QuarantineEntity? = store.transportDao().quarantine(PREFIX + digest)

    private fun insert(digest: String, blob: ByteArray, state: QuarantineState) {
        makeRoom()
        add(PREFIX + digest, blob, state, null)
    }

    private fun add(id: String, blob: ByteArray, state: QuarantineState, note: String?) {
        val now = nowMs()
        val lost = if (id != OVERFLOW && state in LOSSES) nextNumber() else null
        store.addQuarantine(
            QuarantineEntity(
                id = id, envelope = blob, sizeBytes = blob.size, contactId = null, relationshipId = null,
                receivedAtMs = now, deadlineMs = now + RETENTION_MS, state = state,
                terminal = state != QuarantineState.Pending, processedAtMs = lost, lastError = note,
            ),
            now,
        )
    }

    private fun update(row: QuarantineEntity, state: QuarantineState) {
        val stamp = if (state in LOSSES) nextNumber() else nowMs()
        store.transportDao().updateQuarantine(
            row.copy(state = state, terminal = state != QuarantineState.Pending, processedAtMs = stamp),
        )
    }

    /** Keeps one table slot free for the counter row. */
    private fun makeRoom() {
        while (rows().size >= StorageLimits.MAX_QUARANTINE_ENTRIES - 1) evict()
    }

    private fun evict() {
        val settled = rows().filter { it.state != QuarantineState.Pending && it.lastError != HELD }
        val victim = checkNotNull(
            settled.firstOrNull { it.state == QuarantineState.Consumed } ?: settled.firstOrNull(),
        ) { "deferred ledger is full of held custody" }
        store.removeReleasedQuarantine(listOf(victim.id))
        if (victim.state !in LOSSES) return
        val folded = folded()
        val expired = victim.state == QuarantineState.Expired
        save(
            folded.copy(
                expired = folded.expired + if (expired) 1 else 0,
                refused = folded.refused + if (expired) 0 else 1,
                newest = maxOf(folded.newest, number(victim)),
            ),
        )
    }

    /** What the counter row holds: losses whose own row was evicted, and the last number given out. */
    private data class Folded(val expired: Int, val refused: Int, val newest: Long, val last: Long)

    private fun folded(): Folded {
        val parts = store.transportDao().quarantine(OVERFLOW)?.lastError?.split(',').orEmpty()
        return Folded(
            parts.getOrNull(0)?.toInt() ?: 0, parts.getOrNull(1)?.toInt() ?: 0,
            parts.getOrNull(2)?.toLong() ?: 0, parts.getOrNull(3)?.toLong() ?: 0,
        )
    }

    private fun save(folded: Folded) {
        val note = with(folded) { "$expired,$refused,$newest,$last" }
        val counter = store.transportDao().quarantine(OVERFLOW)
        if (counter == null) {
            add(OVERFLOW, UNKNOWN, QuarantineState.Expired, note)
        } else {
            store.transportDao().updateQuarantine(counter.copy(lastError = note))
        }
    }

    private fun number(row: QuarantineEntity): Long = row.processedAtMs ?: 0

    /** Larger than every number in use, including the times older versions left in lost rows. */
    private fun nextNumber(): Long {
        val folded = folded()
        val used = rows().filter { it.state in LOSSES }.maxOfOrNull { number(it) } ?: 0
        val next = maxOf(folded.last, used) + 1
        save(folded.copy(last = next))
        return next
    }

    private fun decode(blob: ByteArray): PacketRoute? =
        if (blob.size == ENDPOINT_BYTES) decodeEndpoints(blob) else null

    private companion object {
        const val PREFIX = "deferred:"
        const val OVERFLOW = "deferred:overflow"
        const val HELD = "held"

        /** Row ordering only; expiry is the engine's decision. */
        const val RETENTION_MS = 24L * 3600 * 1000

        /** The blob column may not be empty. */
        val UNKNOWN = byteArrayOf(0)
        val LOSSES = setOf(QuarantineState.Expired, QuarantineState.Rejected)
    }
}
