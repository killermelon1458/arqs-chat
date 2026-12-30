package us.voidpoint.arqs.chat.files.transfer

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CTX = "relationship"
private const val CHUNK = 64L

class TransferCoordinatorTest {
    private var clock = 1_000_000L

    private inner class Side : TransferStore, TransferControls, TransferFiles {
        val records = LinkedHashMap<TransferKey, TransferRecord>()
        val disk = Disk()
        var allowed = true
        /** Transfers whose chat entry still exists. */
        val kept = HashSet<TransferKey>()
        val outbox = ArrayDeque<(Side) -> Unit>()
        val discarded = mutableListOf<String>()
        var cancels = 0
        var chunksOut = 0
        var framesOut = 0
        var stalls = 0
        /** How many chunks the receiver had at each stall. */
        val stalledHaving = mutableListOf<Int>()
        lateinit var coordinator: TransferCoordinator
        lateinit var engine: FakeEngine

        init { restart() }

        fun restart() {
            engine = FakeEngine(disk) { it.substringAfter(':').toLong() }
            coordinator = TransferCoordinator(
                engine, this, this, this,
                maxFrame = { CHUNK + TransferCoordinator.CHUNK_OVERHEAD }, window = { 16 }, now = { clock },
            )
            coordinator.start()
        }

        override fun get(key: TransferKey) = records[key]
        override fun all() = records.values.toList()
        override fun put(record: TransferRecord) {
            if (record.stalledUntil != 0L && records[record.key]?.stalledUntil == 0L) {
                stalls++
                stalledHaving += b.engine.status(record.key)?.validatedCount ?: 0
            }
            records[record.key] = record
        }
        override fun delete(key: TransferKey) { records.remove(key) }
        override fun peerAllowed(context: String) = allowed
        override fun shown(key: TransferKey) = key in kept
        override fun offer(key: TransferKey, size: Long) { outbox += { it.coordinator.onOffer(key.context, key.transferId, size) } }
        override fun accept(key: TransferKey, maxFrame: Long) { outbox += { it.coordinator.onAccept(key.context, key.transferId, maxFrame) } }
        override fun cancel(key: TransferKey) { cancels++; outbox += { it.coordinator.onCancel(key.context, key.transferId) } }
        override fun flow(key: TransferKey, state: FlowState, seq: Long) {
            outbox += { it.coordinator.onFlow(key.context, key.transferId, seq, state) }
        }
        override fun discard(ref: String, sending: Boolean) { discarded += ref }

        fun state(key: TransferKey) = records[key]?.state
    }

    private val a = Side()
    private val b = Side()

    /** Controls are reliable; frames go through [deliver], which returns how many copies arrive. */
    private fun pump(rounds: Int = 200, inboxRead: Boolean = true, deliver: (Int) -> Int = { 1 }) {
        var frames = 0
        repeat(rounds) {
            var moved = false
            for ((from, to) in listOf(a to b, b to a)) {
                while (from.outbox.isNotEmpty()) { from.outbox.removeFirst()(to); moved = true }
                // Frames are delivered as they are polled, so between rounds nothing is queued.
                if (inboxRead) from.coordinator.inboxEmpty()
                from.coordinator.tick()
                while (true) {
                    val frame = from.coordinator.poll(CTX) ?: break
                    moved = true
                    from.framesOut++
                    if (String(frame).startsWith("Chunk")) from.chunksOut++
                    repeat(deliver(frames++)) { to.coordinator.onFrame(CTX, frame) }
                }
            }
            if (!moved) return
        }
    }

    private fun start(chunks: Int = 40, accept: Boolean = true): TransferKey {
        val key = TransferKey(CTX, UUID.randomUUID())
        assertTrue(a.coordinator.send(CTX, key.transferId, "src:${chunks * CHUNK}", chunks * CHUNK))
        while (a.outbox.isNotEmpty()) a.outbox.removeFirst()(b)
        if (accept) assertTrue(b.coordinator.accept(key, "dst-${key.transferId}"))
        return key
    }

    private fun assertDelivered(key: TransferKey) {
        assertEquals(TransferState.Done, a.state(key))
        assertEquals(TransferState.Done, b.state(key))
        assertFalse("received file kept", b.discarded.any { it.startsWith("dst") })
    }

    /** Runs a transfer until [frames] frames were delivered, losing the rest. */
    private fun partly(key: TransferKey, frames: Int = 12) {
        pump(rounds = 20) { if (it < frames) 1 else 0 }
        assertEquals(TransferState.Active, b.state(key))
    }

    private fun later(times: Int = 8, deliver: (Int) -> Int = { 1 }) = repeat(times) {
        clock += TransferCoordinator.MAX_BACKOFF_MS
        pump(deliver = deliver)
    }

    @Test
    fun completes() {
        val key = start()
        pump()
        assertDelivered(key)
        assertEquals(40, a.chunksOut)
        assertEquals(listOf("src:${40 * CHUNK}"), a.discarded)
    }

    @Test
    fun resumesAfterEitherSideRestarts() {
        for (restartSender in listOf(true, false)) {
            val key = start()
            partly(key)
            (if (restartSender) a else b).restart()
            later()
            assertDelivered(key)
        }
    }

    @Test
    fun manifestLostWithAReceiverRestart() {
        val key = start()
        while (b.outbox.isNotEmpty()) b.outbox.removeFirst()(a)
        a.coordinator.poll(CTX)
        b.restart()
        later()
        assertDelivered(key)
    }

    @Test
    fun goesOnWhileMessagesKeepTheInboxFromBeingEmpty() {
        for (restart in listOf(false, true)) {
            val key = start()
            partly(key)
            if (restart) b.restart()
            val before = b.engine.status(key)!!.validatedCount
            // A text every ten seconds: each read of the inbox brings one, so none is ever empty.
            repeat(2) {
                clock += 10_000
                b.coordinator.inboxRead()
                pump(inboxRead = false)
            }
            assertEquals("not before it is clear that nothing waits", before, b.engine.status(key)!!.validatedCount)
            repeat(30) {
                clock += 10_000
                b.coordinator.inboxRead()
                pump(inboxRead = false)
            }
            assertDelivered(key)
        }
    }

    @Test
    fun whatIsStillQueuedIsNeverAskedForAgain() {
        for (restart in listOf(false, true)) {
            val before = a.chunksOut
            val key = start()
            // Everything the sender uploads waits at the server, and the receiver cannot read it.
            val queued = mutableListOf<ByteArray>()
            fun exchange(read: Boolean) = repeat(20) {
                while (b.outbox.isNotEmpty()) b.outbox.removeFirst()(a)
                while (a.outbox.isNotEmpty()) a.outbox.removeFirst()(b)
                if (read) b.coordinator.inboxEmpty()
                a.coordinator.tick()
                b.coordinator.tick()
                while (true) { b.coordinator.poll(CTX)?.let { a.coordinator.onFrame(CTX, it) } ?: break }
                while (true) {
                    val frame = a.coordinator.poll(CTX) ?: break
                    if (String(frame).startsWith("Chunk")) a.chunksOut++
                    queued += frame
                }
            }
            exchange(read = false)
            // The manifest is at the head of the queue.
            b.coordinator.onFrame(CTX, queued.removeAt(0))
            exchange(read = false)
            val sent = a.chunksOut
            if (restart) b.restart()
            repeat(5) {
                clock += 60_000
                exchange(read = false)
            }
            assertEquals("restart $restart", sent, a.chunksOut)
            // One of them is lost; the rest arrive, the inbox runs empty, and only that one is sent again.
            queued.removeAt(0)
            queued.forEach { b.coordinator.onFrame(CTX, it) }
            later()
            assertDelivered(key)
            assertEquals("restart $restart", 41, a.chunksOut - before)
        }
    }

    @Test
    fun aSlowReceiverDoesNotAskAgainForWhatIsStillOnItsWay() {
        val key = start()
        // Everything the sender uploads waits at the server.
        val queued = mutableListOf<ByteArray>()
        fun upload() = repeat(20) {
            while (b.outbox.isNotEmpty()) b.outbox.removeFirst()(a)
            while (a.outbox.isNotEmpty()) a.outbox.removeFirst()(b)
            a.coordinator.tick()
            b.coordinator.tick()
            while (true) { b.coordinator.poll(CTX)?.let { a.coordinator.onFrame(CTX, it) } ?: break }
            while (true) { queued += a.coordinator.poll(CTX) ?: break }
        }
        upload()
        val first = queued.size
        assertTrue(first > 0)
        // It trickles in for many minutes, and the network changes on the way.
        repeat(6) {
            clock += 20_000
            b.coordinator.onFrame(CTX, queued.removeAt(0))
            b.coordinator.nudgeNow()
            upload()
        }
        val sent = queued.size + 6
        assertTrue("$sent of $first and new requests", sent <= 40)
        // Once nothing has arrived for a while, the lost ones are asked for again.
        queued.clear()
        later()
        assertDelivered(key)
    }

    @Test
    fun lostAndDuplicatedFrames() {
        val key = start()
        var sent = 0
        val lossy: (Int) -> Int = { if (sent++ % 3 == 0) 0 else 2 }
        pump(deliver = lossy)
        later(30, lossy)
        assertDelivered(key)
    }

    @Test
    fun cancelFromEachSideAndBeforeTheOffer() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            (if (bySender) a else b).coordinator.cancel(key)
            later()
            assertEquals(TransferState.Cancelled, a.state(key))
            assertEquals(TransferState.Cancelled, b.state(key))
            assertTrue("dst-${key.transferId}" in b.discarded)
        }
        val early = TransferKey(CTX, UUID.randomUUID())
        b.coordinator.onCancel(CTX, early.transferId)
        b.coordinator.onOffer(CTX, early.transferId, CHUNK)
        assertEquals(TransferState.Tombstone, b.state(early))
        clock += TransferCoordinator.RETENTION_MS
        b.coordinator.tick()
        assertNull(b.state(early))
    }

    @Test
    fun blockStopsEverythingAndSendsNothing() {
        for (blocker in listOf(a, b)) {
            a.allowed = true
            b.allowed = true
            val key = start()
            partly(key)
            val cancels = blocker.cancels
            blocker.allowed = false
            blocker.coordinator.dropContact(CTX)
            val sent = blocker.framesOut
            later()
            assertEquals(TransferState.Cancelled, blocker.state(key))
            assertEquals(sent, blocker.framesOut)
            assertEquals(cancels, blocker.cancels)
        }
    }

    @Test
    fun offerLimitsAndRateLimitedRefusals() {
        repeat(40) { b.coordinator.onOffer(CTX, UUID.randomUUID(), 1) }
        assertEquals(TransferCoordinator.MAX_OFFERS_PER_CONTACT, b.records.size)
        assertEquals(TransferCoordinator.REFUSALS_PER_MINUTE, b.cancels)
        for (contact in 1..9) repeat(20) { b.coordinator.onOffer("c$contact", UUID.randomUUID(), 1) }
        assertEquals(TransferCoordinator.MAX_OFFERS, b.records.size)
    }

    @Test
    fun activeLimits() {
        fun offer(context: String) = TransferKey(context, UUID.randomUUID())
            .also { b.coordinator.onOffer(context, it.transferId, 1) }
        repeat(4) { assertTrue(b.coordinator.accept(offer(CTX), "d")) }
        val fifth = offer(CTX)
        assertTrue(b.coordinator.accept(fifth, "d"))
        assertTrue("over the limit for one contact, so it waits", b.records[fifth]!!.queued)
        repeat(4) { assertTrue(b.coordinator.accept(offer("c2"), "d")) }
        val ninth = offer("c3")
        assertTrue(b.coordinator.accept(ninth, "d"))
        assertTrue("over the limit in all", b.records[ninth]!!.queued)
        b.coordinator.cancel(b.records.keys.first { it.context == "c2" })
        b.coordinator.tick()
        assertEquals("starts by itself once there is room", TransferState.Accepted, b.state(ninth))
        assertTrue(b.records[fifth]!!.queued)
    }

    @Test
    fun aPausedTransferAsksForNothingUntilResumed() {
        val key = start()
        partly(key)
        b.engine.paused = true
        b.coordinator.tick()
        later(2)
        assertEquals(TransferReason.Paused, b.records[key]!!.reason)
        assertEquals(TransferState.Active, b.state(key))
        assertTrue(b.coordinator.resume(key))
        later()
        assertDelivered(key)
    }

    @Test
    fun offerAndCancelLoopsAreCapped() {
        repeat(150) {
            clock++
            val id = UUID.randomUUID()
            b.coordinator.onOffer(CTX, id, 1)
            b.coordinator.onCancel(CTX, id)
        }
        assertEquals(TransferCoordinator.MAX_TOMBSTONES, b.records.size)
    }

    @Test
    fun tombstonesAreCapped() {
        repeat(150) { clock++; b.coordinator.onCancel(CTX, UUID.randomUUID()) }
        assertEquals(TransferCoordinator.MAX_TOMBSTONES, b.records.size)
    }

    @Test
    fun windowBoundsChunksOutstanding() {
        repeat(3) { start() }
        var waiting = 0
        var most = 0
        repeat(200) {
            for ((from, to) in listOf(a to b, b to a)) {
                while (from.outbox.isNotEmpty()) from.outbox.removeFirst()(to)
                from.coordinator.tick()
            }
            // Count what the requests ask for before any of it arrives.
            val requests = generateSequence { b.coordinator.poll(CTX) }.toList()
            requests.forEach { a.coordinator.onFrame(CTX, it) }
            val chunks = generateSequence { a.coordinator.poll(CTX) }.toList()
            waiting = chunks.count { String(it).startsWith("Chunk") }
            most = maxOf(most, waiting)
            chunks.forEach { b.coordinator.onFrame(CTX, it) }
        }
        assertTrue("outstanding $most", most in 1..16)
        assertTrue(b.records.values.all { it.state == TransferState.Done })
    }

    /** The peer asks for the same chunk over and over, thirty times in all. */
    /** The stages a transfer can be cancelled in; each leaves it there. */
    private val stages: List<Pair<String, () -> TransferKey>> = listOf(
        "waiting" to { start(accept = false) },
        "accepted" to { start() },
        "transferring" to { start().also { partly(it) } },
        "paused by the sender" to { start().also { partly(it); a.coordinator.pause(it); later() } },
        "paused by the receiver" to { start().also { partly(it); b.coordinator.pause(it); later() } },
        "paused by both" to { start().also { partly(it); a.coordinator.pause(it); b.coordinator.pause(it); later() } },
        "at the resend limit" to {
            start(chunks = 2).also { key ->
                partly(key, frames = 1)
                askAgain(key)
                assertTrue(a.records[key]!!.stalledUntil > clock)
            }
        },
    )

    private fun assertEnded(key: TransferKey, by: Side, stage: String) {
        val other = if (by === a) b else a
        val own = by.records[key]!!
        assertEquals(stage, TransferState.Cancelled, own.state)
        assertTrue(stage, own.reason == TransferReason.ByUser || own.reason == TransferReason.Declined)
        assertEquals(stage, TransferState.Cancelled, other.state(key))
        assertEquals(stage, TransferReason.ByPeer, other.records[key]!!.reason)
        assertTrue("$stage: the peer was told", own.stalls > 0)
        assertTrue("$stage: nothing left to clean", a.records[key]?.cleanup != true && b.records[key]?.cleanup != true)
        if (b.records[key]!!.ref != null) assertTrue(stage, "dst-${key.transferId}" in b.discarded)
    }

    /** Nothing late or repeated brings it back, and no file data moves. */
    private fun assertStaysEnded(key: TransferKey, late: List<Pair<Side, ByteArray>>, stage: String) {
        val chunks = a.chunksOut
        repeat(2) {
            a.coordinator.onFlow(CTX, key.transferId, 100L + it, FlowState.Running)
            b.coordinator.onFlow(CTX, key.transferId, 100L + it, FlowState.Running)
            b.coordinator.onOffer(CTX, key.transferId, 40 * CHUNK)
            a.coordinator.onAccept(CTX, key.transferId, CHUNK + TransferCoordinator.CHUNK_OVERHEAD)
            late.forEach { (to, frame) -> to.coordinator.onFrame(CTX, frame) }
            assertFalse(stage, b.coordinator.accept(key, "again"))
            assertFalse(stage, a.coordinator.resume(key))
            assertFalse(stage, b.coordinator.resume(key))
            later(times = 2)
        }
        assertEquals(stage, TransferState.Cancelled, a.state(key))
        assertEquals(stage, TransferState.Cancelled, b.state(key))
        assertEquals("$stage: no file data", chunks, a.chunksOut)
    }

    @Test
    fun eitherSideCancelsAtAnyStage() {
        for ((stage, begin) in stages) {
            for (bySender in listOf(true, false)) {
                val key = begin()
                val by = if (bySender) a else b
                by.coordinator.cancel(key)
                assertEquals("$stage: final at once", TransferState.Cancelled, by.state(key))
                later()
                assertEnded(key, by, "$stage, ${if (bySender) "sender" else "receiver"}")
                assertStaysEnded(key, emptyList(), stage)
            }
        }
    }

    @Test
    fun aPeerThatIsOfflineIsToldWhenItReconnects() {
        for ((stage, begin) in stages) {
            for (bySender in listOf(true, false)) {
                val key = begin()
                val by = if (bySender) a else b
                val other = if (bySender) b else a
                // The peer is away: what is sent to it waits, also across a restart of this side.
                by.kept += key
                by.coordinator.cancel(key)
                if (!bySender) assertTrue(stage, b.records[key]!!.ref == null || "dst-${key.transferId}" in b.discarded)
                by.restart()
                // Unpaused transfers expire after a week without progress anyway.
                clock += if (stage.startsWith("paused")) 3 * TransferCoordinator.EXPIRY_MS else TransferCoordinator.EXPIRY_MS / 2
                by.coordinator.tick()
                other.restart()
                later()
                assertEnded(key, by, "$stage, offline, ${if (bySender) "sender" else "receiver"}")
                assertStaysEnded(key, emptyList(), stage)
            }
        }
    }

    @Test
    fun aCancelWithoutARouteIsSaidOnceThereIsOne() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            val by = if (bySender) a else b
            by.allowed = false
            by.coordinator.cancel(key)
            later()
            assertEquals(TransferState.Cancelled, by.state(key))
            assertEquals(0, by.records[key]!!.stalls)
            assertEquals(0, by.outbox.size)
            by.restart()
            by.allowed = true
            later()
            assertEnded(key, by, "no route")
        }
    }

    @Test
    fun lateAndRepeatedFramesDoNotRestartACancelledTransfer() {
        for (bySender in listOf(true, false)) {
            val key = start()
            val seen = mutableListOf<Pair<Side, ByteArray>>()
            // Keep every frame of a partial run, delivering only the first few.
            var count = 0
            repeat(20) {
                for ((from, to) in listOf(a to b, b to a)) {
                    while (from.outbox.isNotEmpty()) from.outbox.removeFirst()(to)
                    from.coordinator.tick()
                    while (true) {
                        val frame = from.coordinator.poll(CTX) ?: break
                        seen += to to frame
                        if (count++ < 12) to.coordinator.onFrame(CTX, frame)
                    }
                }
            }
            (if (bySender) a else b).coordinator.cancel(key)
            later()
            assertStaysEnded(key, seen, "late frames")
        }
    }

    @Test
    fun bothCancellingEndsItForBoth() {
        val key = start()
        partly(key)
        a.coordinator.cancel(key)
        b.coordinator.cancel(key)
        later()
        assertEquals(TransferReason.ByUser, a.records[key]!!.reason)
        assertEquals(TransferReason.ByUser, b.records[key]!!.reason)
    }

    /** An older app pauses nothing and may not act on a cancel; this side is still finished. */
    @Test
    fun aPeerThatIgnoresTheCancelGetsNothingAndGivesNothing() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            val by = if (bySender) a else b
            val other = if (bySender) b else a
            val chunks = a.chunksOut
            by.coordinator.cancel(key)
            by.outbox.clear()
            repeat(8) {
                clock += TransferCoordinator.MAX_BACKOFF_MS
                other.coordinator.tick()
                while (other.outbox.isNotEmpty()) other.outbox.removeFirst()(by)
                while (true) { by.coordinator.onFrame(CTX, other.coordinator.poll(CTX) ?: break) }
                by.coordinator.tick()
                assertNull("no file data or requests", by.coordinator.poll(CTX))
            }
            assertEquals(TransferState.Cancelled, by.state(key))
            assertTrue("at most what was already asked for", a.chunksOut - chunks <= 40)
            // What it went on sending made this side say again that it had cancelled.
            assertTrue(by.cancels > 1)
        }
    }

    @Test
    fun aSendCancelledAfterTheFileArrivedSaysSo() {
        val key = start()
        // Everything but the receiver's confirmation arrives.
        val confirmations = mutableListOf<ByteArray>()
        repeat(40) {
            for ((from, to) in listOf(a to b, b to a)) {
                while (from.outbox.isNotEmpty()) from.outbox.removeFirst()(to)
                from.coordinator.tick()
                while (true) {
                    val frame = from.coordinator.poll(CTX) ?: break
                    if (String(frame).startsWith("Complete|")) confirmations += frame else to.coordinator.onFrame(CTX, frame)
                }
            }
        }
        assertEquals(TransferState.Done, b.state(key))
        a.coordinator.cancel(key)
        a.coordinator.onFrame(CTX, confirmations.first())
        assertEquals(TransferReason.ArrivedFirst, a.records[key]!!.reason)
        later()
        assertEquals("the received file stays", TransferState.Done, b.state(key))
        assertFalse("dst-${key.transferId}" in b.discarded)
    }

    @Test
    fun howAShownTransferEndedIsKept() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            a.kept += key
            b.kept += key
            val by = if (bySender) a else b
            by.coordinator.cancel(key)
            later()
            clock += 4 * TransferCoordinator.RETENTION_MS
            a.restart()
            b.restart()
            later()
            assertEnded(key, by, "kept")
            assertNull("engine state is dropped", a.engine.status(key))
            assertNull(b.engine.status(key))
        }
    }

    /**
     * The server drops what waits for a week. An unpaused transfer has expired by then; a paused one
     * must still hear of the cancel.
     */
    @Test
    fun aPeerAwayLongerThanTheServerKeepsPacketsStillHears() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            val by = if (bySender) a else b
            val other = if (bySender) b else a
            other.coordinator.pause(key)
            later()
            by.kept += key
            by.coordinator.cancel(key)
            by.outbox.clear()
            clock += TransferCoordinator.TELL_AGAIN_MS
            by.coordinator.tick()
            later()
            assertEquals("said again", TransferState.Cancelled, other.state(key))
        }
    }

    /** Also when every repeat was missed, what the peer does next is answered. */
    @Test
    fun aPausedPeerThatHeardNothingLearnsWhenItResumes() {
        for (bySender in listOf(true, false)) {
            val key = start()
            partly(key)
            val by = if (bySender) a else b
            val other = if (bySender) b else a
            other.coordinator.pause(key)
            later()
            by.kept += key
            by.coordinator.cancel(key)
            repeat(TransferCoordinator.CANCEL_TELLS + 1) {
                by.outbox.clear()
                clock += TransferCoordinator.TELL_AGAIN_MS
                by.coordinator.tick()
            }
            by.outbox.clear()
            assertEquals(TransferState.Active, other.state(key))
            assertTrue(other.coordinator.resume(key))
            later()
            assertEquals(TransferState.Cancelled, other.state(key))
        }
    }

    private fun askAgain(key: TransferKey) {
        val request = "Request|${key.transferId}||0".toByteArray()
        repeat(30) {
            a.coordinator.onFrame(CTX, request)
            while (a.coordinator.poll(CTX) != null) a.chunksOut++
        }
    }

    @Test
    fun aPeerAskingWithoutProgressIsPausedWithGrowingWaitsAndAtLastExpires() {
        val key = start(chunks = 2)
        partly(key, frames = 1)
        val waits = mutableListOf<Long>()
        repeat(4) {
            askAgain(key)
            val record = a.records[key]!!
            assertEquals("paused, not failed", TransferState.Active, record.state)
            assertTrue(record.stalledUntil > clock)
            waits += record.stalledUntil - clock
            // Nothing more leaves while it waits.
            val sent = a.chunksOut
            askAgain(key)
            assertEquals(sent, a.chunksOut)
            clock = record.stalledUntil
            a.coordinator.tick()
            assertEquals("tries again by itself", 0L, a.records[key]!!.stalledUntil)
        }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L), waits)
        assertTrue("a bounded number of chunks", a.chunksOut < 60)
        clock += TransferCoordinator.EXPIRY_MS
        a.coordinator.tick()
        assertEquals(TransferReason.Expired, a.records[key]!!.reason)
    }

    @Test
    fun aPeerCannotRefillTheResendBudgetBySayingThatItGoesOn() {
        val key = start(chunks = 2)
        partly(key, frames = 1)
        val request = "Request|${key.transferId}||0".toByteArray()
        repeat(30) {
            a.coordinator.onFlow(CTX, key.transferId, it + 1L, FlowState.Running)
            a.coordinator.onFrame(CTX, request)
            while (a.coordinator.poll(CTX) != null) a.chunksOut++
        }
        assertTrue(a.records[key]!!.stalledUntil > clock)
        assertTrue(a.chunksOut < 15)
    }

    @Test
    fun aTransferThatKeepsMakingProgressNeverStalls() {
        for (keepOneIn in listOf(2, 4, 8)) {
            val random = kotlin.random.Random(keepOneIn)
            val key = start(chunks = 200)
            val before = a.chunksOut
            var waited = 0
            while (a.state(key)?.open == true && waited++ < 2000) {
                later(times = 1) { if (random.nextInt(keepOneIn) == 0) 1 else 0 }
            }
            assertTrue(
                "$keepOneIn stalls=${a.stalls} have=${b.engine.status(key)?.validatedCount} a=${a.state(key)} b=${b.state(key)} out=${a.chunksOut - before} sends=${a.records[key]?.chunkSends}",
                a.state(key) == TransferState.Done && b.state(key) == TransferState.Done,
            )
            assertTrue("resends far past the chunk count", a.chunksOut - before > 200 * (keepOneIn - 1) / 2)
            // Only the last few chunks, where one can be lost many times with nothing else to show, may wait.
            assertTrue("loss of one in $keepOneIn: stalled with ${a.stalledHaving}", a.stalledHaving.all { it > 200 - 16 })
            a.stalledHaving.clear()
        }
    }

    @Test
    fun aPauseByEitherSideKeepsWhatArrivedAndOutlastsRestartsAndExpiry() {
        for (receiverPauses in listOf(true, false)) {
            val key = start()
            partly(key)
            val who = if (receiverPauses) b else a
            val other = if (receiverPauses) a else b
            val received = b.engine.status(key)!!.validatedCount
            assertTrue(who.coordinator.pause(key))
            later()
            val sent = a.chunksOut
            assertEquals(FlowState.Paused, other.records[key]!!.peerHold)
            a.restart()
            b.restart()
            clock += 3 * TransferCoordinator.EXPIRY_MS
            later()
            assertEquals("nothing is sent while paused", sent, a.chunksOut)
            assertEquals(TransferState.Active, a.state(key))
            assertEquals(TransferState.Active, b.state(key))
            assertTrue(who.records[key]!!.pausedByUser)
            assertTrue(b.engine.status(key)!!.validatedCount >= received)
            // The side that did not pause cannot end the pause.
            assertFalse(other.coordinator.resume(key) && other.records[key]!!.peerHold == FlowState.Running)
            later()
            assertEquals(sent, a.chunksOut)
            assertTrue(who.coordinator.resume(key))
            later()
            assertDelivered(key)
        }
    }

    @Test
    fun whenBothPausedBothMustResume() {
        val key = start()
        partly(key)
        assertTrue(a.coordinator.pause(key))
        assertTrue(b.coordinator.pause(key))
        later()
        assertTrue(a.coordinator.resume(key))
        later()
        assertEquals(TransferState.Active, b.state(key))
        assertTrue(b.coordinator.resume(key))
        later()
        assertDelivered(key)
    }

    @Test
    fun aLateResumeOrPauseChangesNothing() {
        val key = start()
        partly(key)
        a.coordinator.onFlow(CTX, key.transferId, 5, FlowState.Paused)
        a.coordinator.onFlow(CTX, key.transferId, 4, FlowState.Running)
        assertEquals(FlowState.Paused, a.records[key]!!.peerHold)
        a.coordinator.onFlow(CTX, key.transferId, 6, FlowState.Running)
        a.coordinator.onFlow(CTX, key.transferId, 5, FlowState.Paused)
        assertEquals(FlowState.Running, a.records[key]!!.peerHold)
    }

    @Test
    fun expiresWithoutProgressAndCleansUp() {
        val key = start()
        partly(key)
        clock += TransferCoordinator.EXPIRY_MS
        b.coordinator.tick()
        assertEquals(TransferReason.Expired, b.records[key]!!.reason)
        assertTrue("dst-${key.transferId}" in b.discarded)
        assertFalse(b.records[key]!!.cleanup)
    }

    @Test
    fun interruptedCleanupIsRepeated() {
        val key = start()
        partly(key)
        b.records[key] = b.records[key]!!.copy(state = TransferState.Cancelled, cleanup = true)
        b.restart()
        assertTrue("dst-${key.transferId}" in b.discarded)
    }
}
