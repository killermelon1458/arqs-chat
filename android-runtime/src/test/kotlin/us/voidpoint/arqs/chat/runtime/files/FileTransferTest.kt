package us.voidpoint.arqs.chat.runtime.files

import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.limits.LimitValues
import us.voidpoint.arqs.chat.core.limits.PacketCheck
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.files.SingleFile
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.platform.harness.respond
import us.voidpoint.arqs.chat.runtime.platform.harness.complete
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.FileTransferEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class FileTransferTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node(features: List<String> = emptyList()) = Node(network, features).also { nodes += it }
    private fun connected() = node().let { a -> node().let { b -> connect(a, b); a to b } }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun content(size: Int) = Random(size).nextBytes(size)

    private suspend fun exchange(sender: Node, receiver: Node) {
        sender.runtime.sync()
        receiver.runtime.sync()
        sender.runtime.sync()
    }

    private fun Node.received(peer: Node, id: UUID) =
        chat.fileDao().file(identity, peer.identity, id.toString())

    private fun Node.sent(peer: Node, id: UUID) = history(peer).single { it.messageId == id.toString() }

    private suspend fun Node.sendLarge(peer: Node, bytes: ByteArray): UUID {
        val source = java.io.File.createTempFile("large", ".bin").apply { writeBytes(bytes); deleteOnExit() }
        val id = UUID.randomUUID()
        val result = runtime.transfers.send(conversationId(peer), id, "photo.jpg", "image/jpeg", source) { null }
        assertTrue(result.toString(), result is Admission.Accepted)
        return id
    }

    private fun Node.state(id: UUID) = chat.transferDao().byId(id.toString()).singleOrNull()?.state

    /** Runs both sides until [done] or the round limit. */
    private suspend fun run(a: Node, b: Node, rounds: Int = 60, done: () -> Boolean): Boolean {
        repeat(rounds) {
            if (done()) return true
            a.runtime.sync()
            b.runtime.sync()
        }
        return done()
    }

    @Test
    fun aLargeFileIsOfferedThenDownloadedAndReceipted() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob) // features
        val bytes = content(3_000_000)
        val id = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        assertNull(bob.received(alice, id)!!.localName)
        assertTrue(bob.runtime.transfers.download(bob.conversationId(alice), id) is Admission.Accepted)
        run(alice, bob) { alice.state(id) == "Done" && bob.state(id) == "Done" }
        assertTrue("${alice.state(id)} ${bob.state(id)} bob=${bob.outbox(alice).map { "${it.kind} ${it.dedupeKey} ${it.state}" }} alice=${alice.outbox(bob).map { "${it.kind} ${it.state}" }} inbox=${network.inboxes[alice.endpoint]?.size}", alice.state(id) == "Done" && bob.state(id) == "Done")
        assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, id)!!.localName!!)!!.readBytes())
        assertEquals(Evidence.PeerAccepted, alice.sent(bob, id).evidence)
        assertEquals(SendStatus.Settled, alice.sent(bob, id).sendStatus)
        alice.runtime.maintain()
        bob.runtime.maintain()
        assertTrue("copies stay with history", alice.runtime.files.file(alice.received(bob, id)?.localName ?: alice.chat.fileDao().byMessageId(id.toString()).single().localName!!) != null)
    }

    @Test
    fun aSendInterruptedBeforeItsOfferWasRecordedIsOfferedAfterRestart() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val id = alice.sendLarge(bob, content(500_000))
        val context = alice.chat.transferDao().byId(id.toString()).single().context
        alice.chat.transferDao().delete(context, id.toString())
        alice.restart()
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
    }

    @Test
    fun anIdleTransferUsesNoneOfTheSendLimit() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val id = alice.sendLarge(bob, content(500_000))
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        repeat(600) { alice.runtime.transfers.pump() }
        assertTrue(alice.runtime.outbound.chargeFileSend())
    }

    private fun Node.moved(id: UUID) =
        chat.transferDao().byId(id.toString()).single().let { if (it.sending) it.chunkSends else it.validatedCount.toLong() }

    private fun Node.record(id: UUID) = chat.transferDao().byId(id.toString()).single()

    @Test
    fun aPausedDownloadKeepsWhatArrivedAcrossRestartsAndFinishesWhenResumed() = runBlocking {
        for (receiverPauses in listOf(true, false)) {
            val alice = node(CHAT_FEATURES)
            val bob = node(CHAT_FEATURES)
            connect(alice, bob)
            // Small packets, so that the file has more chunks than are asked for at once.
            alice.setPacketKib(64)
            bob.setPacketKib(64)
            repeat(4) {
                alice.runtime.maintain()
                exchange(alice, bob)
                bob.runtime.maintain()
                exchange(bob, alice)
            }
            val bytes = content(20_000_000)
            val id = alice.sendLarge(bob, bytes)
            assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
            bob.runtime.transfers.download(bob.conversationId(alice), id)
            // The link drops after thirty packets, so that the pause finds the file partly there.
            var taken = 0
            alice.whileSubmitting = { if (++taken == 30) alice.submitFailure = TransportFailure.Temporary }
            // Progress is recorded once a second, so the clocks have to move.
            suspend fun later(rounds: Int, done: () -> Boolean = { false }) = run(alice, bob, rounds) {
                alice.now += 2_000
                bob.now += 2_000
                done()
            }
            assertTrue(later(20) { bob.moved(id) > 0 })
            alice.whileSubmitting = null
            assertNotEquals("Done", bob.state(id))
            fun who() = if (receiverPauses) bob else alice
            fun other() = if (receiverPauses) alice else bob
            assertTrue(who().runtime.transfers.pause(who().conversationId(other()), id, true))
            alice.submitFailure = null
            later(40)
            assertEquals("Paused", other().record(id).peerHold)
            val kept = bob.moved(id)
            alice.restart()
            bob.restart()
            later(40)
            assertEquals(kept, bob.moved(id))
            assertTrue(who().record(id).pausedByUser)
            assertEquals("Active", bob.state(id))
            assertTrue("part of it: $kept", kept > 0 && kept < bob.record(id).chunkCount)
            assertTrue(who().runtime.transfers.pause(who().conversationId(other()), id, false))
            assertTrue("${alice.state(id)} ${bob.state(id)}", later(200) { bob.state(id) == "Done" })
            assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, id)!!.localName!!)!!.readBytes())
        }
    }

    private fun Node.part(id: UUID) =
        record(id).ref?.let { runtime.files.file("chunked/obj/$it") }?.takeIf { it.isFile }

    /** A download that stopped part way: thirty packets arrived and the link then failed. */
    private suspend fun partly(alice: Node, bob: Node, bytes: ByteArray): UUID {
        alice.setPacketKib(64)
        bob.setPacketKib(64)
        repeat(4) {
            alice.runtime.maintain()
            exchange(alice, bob)
            bob.runtime.maintain()
            exchange(bob, alice)
        }
        val id = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        var taken = 0
        alice.whileSubmitting = { if (++taken == 30) alice.submitFailure = TransportFailure.Temporary }
        assertTrue(run(alice, bob, 20) { alice.now += 2_000; bob.now += 2_000; bob.moved(id) > 0 })
        alice.whileSubmitting = null
        alice.submitFailure = null
        return id
    }

    @Test
    fun eitherSideCancelsWhileTheOtherIsOfflineAndTheSenderCanSendAgain() = runBlocking {
        for (features in listOf(CHAT_FEATURES, emptyList())) {
            for (receiverCancels in listOf(true, false)) {
                val alice = node(features)
                val bob = node(features)
                connect(alice, bob)
                val bytes = content(20_000_000)
                val id = partly(alice, bob, bytes)
                val part = bob.part(id)!!
                val who = if (receiverCancels) bob else alice
                val other = if (receiverCancels) alice else bob
                assertTrue(who.runtime.transfers.cancel(who.conversationId(other), id))
                assertEquals("Cancelled", who.state(id))
                if (receiverCancels) assertTrue("deleted at once", !part.exists())
                // The other side is away, and this one restarts before it ever hears.
                who.restart()
                repeat(3) { who.now += 2_000; who.runtime.sync() }
                assertEquals("Cancelled", who.state(id))
                other.restart()
                run(alice, bob, 40) { alice.now += 2_000; bob.now += 2_000; false }
                assertEquals("Cancelled", alice.state(id))
                assertEquals("Cancelled", bob.state(id))
                assertEquals("ByUser", who.record(id).reason)
                assertEquals("ByPeer", other.record(id).reason)
                assertTrue("the part is deleted", !part.exists())
                assertNull(bob.received(alice, id)!!.localName)
                val kept = alice.chat.fileDao().byMessageId(id.toString()).single().localName!!
                assertArrayEquals("the sender's file stays", bytes, alice.runtime.files.file(kept)!!.readBytes())
                assertEquals(SendStatus.Failed, alice.sent(bob, id).sendStatus)
                assertEquals(
                    if (receiverCancels) "TRANSFER_ByPeer" else "TRANSFER_ByUser",
                    alice.sent(bob, id).failureReason,
                )
                // Neither a cancel nor a resume does anything now.
                assertTrue(!who.runtime.transfers.cancel(who.conversationId(other), id))
                assertTrue(!other.runtime.transfers.pause(other.conversationId(who), id, false))
                assertNull("only the sender sends again", bob.runtime.transfers.sendAgain(bob.conversationId(alice), id))
                assertTrue(alice.runtime.transfers.sendAgain(alice.conversationId(bob), id) is Admission.Accepted)
                val again = alice.history(bob).map { UUID.fromString(it.messageId) }.single { it != id }
                assertEquals("one stored copy", kept, alice.chat.fileDao().byMessageId(again.toString()).single().localName)
                assertTrue(run(alice, bob) { bob.state(again) == "Offered" })
                assertTrue(bob.runtime.transfers.download(bob.conversationId(alice), again) is Admission.Accepted)
                assertTrue(run(alice, bob, 300) { alice.now += 2_000; bob.now += 2_000; bob.state(again) == "Done" })
                assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, again)!!.localName!!)!!.readBytes())
                assertEquals("Cancelled", bob.state(id))
            }
        }
    }

    @Test
    fun aWaitingFileIsCancelledOrDeclinedFromEitherSide() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        for (receiverDeclines in listOf(true, false)) {
            val id = alice.sendLarge(bob, content(500_000))
            assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
            val who = if (receiverDeclines) bob else alice
            val other = if (receiverDeclines) alice else bob
            assertTrue(who.runtime.transfers.cancel(who.conversationId(other), id))
            who.restart()
            assertTrue(run(alice, bob) { alice.state(id) == "Cancelled" && bob.state(id) == "Cancelled" })
            assertEquals(if (receiverDeclines) "Declined" else "ByUser", who.record(id).reason)
            assertEquals("ByPeer", other.record(id).reason)
            assertTrue(bob.runtime.transfers.download(bob.conversationId(alice), id) is Admission.Rejected)
        }
    }

    @Test
    fun aLargeFileContinuesAfterBothSidesRestartMidway() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val bytes = content(6_000_000)
        val id = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        assertTrue(run(alice, bob) { (bob.chat.transferDao().byId(id.toString()).single().validatedCount) > 0 })
        assertNotEquals("Done", bob.state(id))
        alice.restart()
        bob.restart()
        assertTrue("${alice.state(id)} ${bob.state(id)}", run(alice, bob, 120) { bob.state(id) == "Done" })
        assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, id)!!.localName!!)!!.readBytes())
    }

    @Test
    fun calculatedSizesMatchRealSealedEnvelopes() {
        val alice = node()
        val bob = node()
        val (relationship, response) = respond(alice, bob)
        complete(alice, response)
        val limits = FileLimits()
        val atLimit = limits.maxPacketPayload().toInt()
        for (size in listOf(1, 23, 24, 255, 256, 65_535, 65_536, atLimit, atLimit + 1, 785_891, 1_048_576)) {
            val envelope = alice.party.e2ee.seal(relationship, ByteArray(size)).envelopeBytes()
            assertEquals("payload $size", limits.envelopeSize(size.toLong()), envelope.size.toLong())
        }
        assertTrue(limits.accountedSize(limits.envelopeSize(atLimit.toLong())) <= limits.packetLimit)
        assertTrue(limits.accountedSize(limits.envelopeSize(atLimit + 1L)) > limits.packetLimit)
    }

    @Test
    fun aFileAtThePacketLimitArrivesAndIsReceipted() = runBlocking {
        val (alice, bob) = connected()
        val name = "data.bin"
        val limits = FileLimits()
        val size = limits.singlePacket(FileFrame.maxMetadataBytes(name, "application/octet-stream")).bytes.toInt()
        assertTrue("above the text bound", size > 131_072)
        val bytes = content(size)
        val id = alice.sendFile(bob, bytes, name)
        val row = alice.outbox(bob).single()
        assertTrue("no file bytes in the row", row.payload!!.size < 100)
        exchange(alice, bob)

        assertTrue(alice.submitted.first().base64Body.length + FileLimits.JSON_OVERHEAD <= limits.packetLimit)
        val stored = bob.received(alice, id)!!
        assertArrayEquals(bytes, bob.runtime.files.read(stored.localName!!))
        assertEquals("data.bin", bob.history(alice).single { it.messageId == id.toString() }.content)
        assertEquals(Evidence.PeerAccepted, alice.sent(bob, id).evidence)
        assertEquals(OutboxState.Terminal, alice.outbox(bob).single().state)
        alice.runtime.maintain()
        assertTrue("outbox files are swept", alice.storedFiles().isEmpty())
        assertEquals(1, bob.storedFiles().size)
    }

    @Test
    fun aQueuedFileSurvivesARestartOnBothSides() = runBlocking {
        val (alice, bob) = connected()
        val bytes = content(5000)
        val id = alice.sendFile(bob, bytes)
        alice.restart()
        alice.runtime.sync()
        bob.restart()
        bob.runtime.sync()
        assertArrayEquals(bytes, bob.runtime.files.read(bob.received(alice, id)!!.localName!!))
    }

    @Test
    fun redeliveryLeavesOneFileAndADeletedOneStaysDeleted() = runBlocking {
        val (alice, bob) = connected()
        val id = alice.sendFile(bob, content(100))
        alice.runtime.sync()
        val delivery = network.inboxes.getValue(bob.endpoint).single()
        bob.runtime.sync()
        network.inboxes.getValue(bob.endpoint) += delivery
        bob.runtime.sync()
        assertEquals(1, bob.history(alice).count { it.messageId == id.toString() })
        assertEquals(1, bob.storedFiles().size)

        val order = bob.history(alice).single { it.messageId == id.toString() }.localOrder
        bob.runtime.lifecycle.deleteHistory(bob.conversationId(alice).toString(), id.toString(), order)
        network.inboxes.getValue(bob.endpoint) += delivery
        bob.runtime.sync()
        bob.runtime.maintain()
        assertNull(bob.received(alice, id))
        assertTrue(bob.storedFiles().isEmpty())
    }

    @Test
    fun fullStorageRefusesAndARetryUsesANewPacket() = runBlocking {
        val (alice, bob) = connected()
        bob.space = 10
        val bytes = content(100)
        val id = alice.sendFile(bob, bytes)
        exchange(alice, bob)

        val refused = bob.received(alice, id)!!
        assertNull(refused.localName)
        assertEquals("RefusedNoSpace", refused.refusal)
        var row = alice.sent(bob, id)
        assertEquals(SendStatus.Failed, row.sendStatus)
        assertEquals("refused:no_space", row.failureReason)
        assertEquals("no delivery receipt", Evidence.ServerAccepted, row.evidence)
        assertTrue(row.retryable)
        val before = alice.attempts(bob)

        bob.space = Long.MAX_VALUE
        assertTrue(alice.runtime.outbound.retry(alice.conversationId(bob), id) is Admission.Accepted)
        val after = alice.attempts(bob)
        assertEquals(before.size + 1, after.size)
        assertNotEquals(before.last().packetId, after.last().packetId)
        bob.runtime.sync()
        alice.runtime.sync()
        row = alice.sent(bob, id)
        assertEquals(Evidence.PeerAccepted, row.evidence)
        assertArrayEquals(bytes, bob.runtime.files.read(bob.received(alice, id)!!.localName!!))
        assertNull(bob.history(alice).single { it.messageId == id.toString() }.failureReason)
    }

    @Test
    fun aSendResultAfterARefusalDoesNotRestoreSent() = runBlocking {
        val (alice, bob) = connected()
        var id: UUID? = null
        alice.whileSubmitting = {
            alice.runtime.outbound.refuseFile(bob.identity, id!!, us.voidpoint.arqs.chat.core.ports.ChatContent.FileCancel.Reason.Quota)
        }
        id = alice.sendFile(bob, content(50))
        alice.runtime.drain()
        assertEquals(1, alice.submitted.size)
        assertEquals(SendStatus.Failed, alice.sent(bob, id).sendStatus)
        assertEquals(OutboxState.Failed, alice.outbox(bob).single().state)
    }

    @Test
    fun theStoredQuotaRefusesFurtherFiles() = runBlocking {
        val (alice, bob) = connected()
        bob.chat.inTransaction {
            bob.chat.fileDao().save(
                FileTransferEntity(
                    bob.identity, alice.identity, "earlier", "c", "r", "big", "a/b",
                    FileLimits.AUTO_ACCEPT_BYTES_PER_CONTACT - 10, "", "f-missing", null, 1,
                ),
            )
        }
        val id = alice.sendFile(bob, content(100))
        exchange(alice, bob)
        assertEquals("RefusedQuota", bob.received(alice, id)!!.refusal)
        assertEquals("refused:quota", alice.sent(bob, id).failureReason)
    }

    @Test
    fun refusalRepliesAreLimitedPerContact() = runBlocking {
        val (alice, bob) = connected()
        bob.space = 0
        repeat(12) {
            alice.sendFile(bob, content(10))
            exchange(alice, bob)
        }
        val replies = bob.chat.supportDatabase()
            .query("SELECT COUNT(*) FROM receipt_intent WHERE kind = 'RefusedNoSpace'")
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals(FileLimits.REFUSALS_PER_MINUTE, replies)
    }

    @Test
    fun aDuplicateNeverCountsAgainstSpace() = runBlocking {
        val (alice, bob) = connected()
        val id = alice.sendFile(bob, content(100))
        alice.runtime.sync()
        val delivery = network.inboxes.getValue(bob.endpoint).single()
        bob.runtime.sync()
        bob.space = 0
        network.inboxes.getValue(bob.endpoint) += delivery
        bob.runtime.sync()
        assertNull(bob.received(alice, id)!!.refusal)
    }

    @Test
    fun aLostPayloadFileFailsTheItemAndSubmitsNothing() = runBlocking {
        val (alice, bob) = connected()
        val id = alice.sendFile(bob, content(100))
        alice.storedFiles().forEach { it.delete() }
        alice.runtime.drain()
        assertTrue(alice.submitted.isEmpty())
        assertEquals(OutboxState.Failed, alice.outbox(bob).single().state)
        assertEquals(SendStatus.Failed, alice.sent(bob, id).sendStatus)
        assertTrue(!alice.sent(bob, id).retryable)
        assertTrue(alice.runtime.outbound.retry(alice.conversationId(bob), id) is Admission.Rejected)
        assertTrue(alice.submitted.isEmpty())
    }

    @Test
    fun aLostEnvelopeFileFailsTheItemAndARetrySealsAgain() = runBlocking {
        val (alice, bob) = connected()
        alice.submitFailure = us.voidpoint.arqs.chat.core.ports.TransportFailure.Temporary
        val id = alice.sendFile(bob, content(100))
        alice.runtime.drain()
        val envelope = String(alice.attempts(bob).single().envelope.drop(6).toByteArray())
        assertTrue(alice.runtime.files.file(envelope)!!.delete())
        alice.submitFailure = null
        alice.now += 3_600_000
        alice.runtime.drain()
        assertEquals(1, alice.submitted.size)
        assertEquals(SendStatus.Failed, alice.sent(bob, id).sendStatus)
        assertTrue(alice.runtime.outbound.retry(alice.conversationId(bob), id) is Admission.Accepted)
        assertEquals(2, alice.submitted.size)
        assertTrue(alice.submitted.last().base64Body.isNotEmpty())
    }

    @Test
    fun atMostFourUnreceiptedFilesPerContact() {
        val (alice, bob) = connected()
        repeat(FileLimits.IN_FLIGHT_PER_CONTACT) { alice.sendFile(bob, content(10)) }
        val id = UUID.randomUUID()
        val frame = FileFrame.encode(
            SingleFile(id, "x", "a/b", java.time.Instant.EPOCH, content(10)),
        )
        val refused = alice.runtime.outbound.sendFile(alice.conversationId(bob), id, "x", frame)
        assertEquals(ErrorCode.RateLimited, (refused as Admission.Rejected).error.code)
        assertTrue(alice.runtime.outbound.abandon(bob.identity, UUID.fromString(alice.history(bob).first().messageId)))
        assertTrue(alice.runtime.outbound.sendFile(alice.conversationId(bob), id, "x", frame) is Admission.Accepted)
    }

    @Test
    fun aTextQueuedAfterFilesIsSubmittedFirst() = runBlocking {
        val (alice, bob) = connected()
        alice.sendFile(bob, content(150_000))
        alice.now += 1000
        alice.send(bob, "quick")
        alice.runtime.drain()
        assertEquals(2, alice.submitted.size)
        assertTrue(alice.submitted[0].base64Body.length < alice.submitted[1].base64Body.length)
    }

    @Test
    fun blockingFailsAnAcceptedFileAtOnceAndKeepsNothingFromABlockedSender() = runBlocking {
        val (alice, bob) = connected()
        val id = alice.sendFile(bob, content(100))
        alice.runtime.sync()
        assertEquals(SendStatus.Settled, alice.sent(bob, id).sendStatus)
        alice.runtime.lifecycle.setBlocked(alice.contactId(bob), true)
        assertEquals(SendStatus.Failed, alice.sent(bob, id).sendStatus)
        assertEquals(OutboxState.Failed, alice.outbox(bob).single().state)

        bob.runtime.lifecycle.setBlocked(bob.contactId(alice), true)
        bob.runtime.sync()
        assertNull(bob.received(alice, id))
        assertTrue(bob.storedFiles().isEmpty())
    }

    @Test
    fun featuresAreLearnedOnceEachWayWithoutALoop() = runBlocking {
        val alice = node(CHAT_FEATURES)
        val bob = node(CHAT_FEATURES)
        connect(alice, bob)
        alice.runtime.lifecycle.setOwnName("Alice")
        repeat(4) {
            alice.runtime.maintain()
            exchange(alice, bob)
            bob.runtime.maintain()
            exchange(bob, alice)
        }
        assertEquals("avatar1,file1,pause1,tacr1,wifi1", bob.chat.installationDao().contact(bob.contactId(alice))!!.features)
        // Bob has no name, so its features travel alone and no name appears.
        assertEquals("avatar1,file1,pause1,tacr1,wifi1", alice.chat.installationDao().contact(alice.contactId(bob))!!.features)
        assertEquals("Peer name", alice.chat.installationDao().contact(alice.contactId(bob))!!.peerName)
        val submitted = alice.submitted.size + bob.submitted.size
        repeat(3) {
            alice.runtime.maintain()
            exchange(alice, bob)
            bob.runtime.maintain()
            exchange(bob, alice)
        }
        assertEquals(submitted, alice.submitted.size + bob.submitted.size)
    }

    private fun Node.setPacketKib(kib: Int) = limitStore.save(LimitValues(packetBytes = kib * 1024L))

    @Test
    fun onlyThePacketSettingChangesTheLargestFileAndTheChunkSize() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val plans = listOf(256, 1024, 4096).map { alice.setPacketKib(it); alice.runtime.transfers.plan()!! }
        assertTrue(plans.map { it.chunkSize }.toString(), plans[0].chunkSize < 200_000 && plans[1].chunkSize > 700_000)
        assertTrue(plans.map { it.limit.bytes }.toString(), plans[1].limit.bytes > 3 * plans[0].limit.bytes)
        // This test device holds at most 1 MiB per payload, which bounds the largest setting.
        assertTrue(plans[2].chunkSize >= plans[1].chunkSize)
    }

    @Test
    fun aLargerPacketSettingSendsTheSameFileInFewerPackets() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.setPacketKib(1024)
        bob.setPacketKib(1024)
        val bytes = content(6_000_000)
        val before = alice.submitted.size
        val id = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        assertTrue(run(alice, bob, 120) { bob.state(id) == "Done" })
        assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, id)!!.localName!!)!!.readBytes())
        assertTrue("${alice.submitted.size - before}", alice.submitted.size - before < 20)
    }

    /** A new installation: default limits, and nothing known about the server. */
    private fun Node.asInstalled() {
        limitStore.save(LimitValues())
        packetChecks.check = PacketCheck()
    }

    private suspend fun Node.transferTo(peer: Node, bytes: ByteArray): UUID {
        runtime.transfers.checkPacketSize(conversationId(peer))
        val id = sendLarge(peer, bytes)
        assertTrue(run(this, peer) { peer.state(id) == "Offered" })
        peer.runtime.transfers.download(peer.conversationId(this), id)
        return id
    }

    private suspend fun arrives(from: Node, to: Node, id: UUID, bytes: ByteArray) {
        assertTrue("${from.state(id)} ${to.state(id)}", run(from, to, 120) { from.state(id) == "Done" && to.state(id) == "Done" })
        assertArrayEquals(bytes, to.runtime.files.file(to.received(from, id)!!.localName!!)!!.readBytes())
    }

    /** Runs [then] once, right after the server took the [count]th piece of a file from here on. */
    private fun Node.afterPieces(count: Int, then: () -> Unit) {
        var taken = 0
        whileSubmitting = {
            if (submitted.last().base64Body.length > 100_000 && ++taken == count) then()
        }
    }

    private fun Node.largestSent() = submitted.maxOf { it.base64Body.length }

    @Test
    fun aNewInstallationUsesLargePacketsOnceTheServerHasTakenOne() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.asInstalled()
        bob.asInstalled()
        network.maxPacketBytes = 1_048_576
        val bytes = content(6_000_000)
        val before = alice.submitted.size
        val id = alice.transferTo(bob, bytes)
        assertEquals("the padding leaves nothing behind", 1, bob.history(alice).count { it.content == "photo.jpg" })
        arrives(alice, bob, id, bytes)
        assertTrue("${alice.submitted.size - before}", alice.submitted.size - before < 20)
        assertEquals(0, bob.runtime.deferredStatus()!!.let { it.refused + it.expired + it.pending })

        // Known from now on, also after a restart.
        alice.restart()
        val checked = alice.submitted.size
        alice.runtime.transfers.checkPacketSize(alice.conversationId(bob))
        assertEquals(checked, alice.submitted.size)
        assertEquals(1_048_576, alice.limits.sendingBytes())
    }

    @Test
    fun aServerThatRefusesTheDefaultSizeCostsNoTransfer() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.asInstalled()
        bob.asInstalled()
        network.maxPacketBytes = 262_144
        val bytes = content(3_000_000)
        val id = alice.transferTo(bob, bytes)
        val refused = alice.submitted.count { it.base64Body.length > 262_144 }
        assertEquals("only the padding", 1, refused)
        arrives(alice, bob, id, bytes)
        assertEquals("nothing was offered twice", 1, alice.chat.transferDao().all().size)
        alice.restart()
        exchange(alice, bob)
        val again = content(700_000)
        arrives(alice, bob, alice.transferTo(bob, again), again)
        assertEquals("not tried again", refused, alice.submitted.count { it.base64Body.length > 262_144 })
    }

    @Test
    fun withoutAnAnswerTheSmallerSizeIsUsed() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.asInstalled()
        alice.submitFailure = TransportFailure.Temporary
        alice.runtime.transfers.checkPacketSize(alice.conversationId(bob))
        alice.submitFailure = null
        alice.submitted.clear()
        val bytes = content(3_000_000)
        arrives(alice, bob, alice.transferTo(bob, bytes), bytes)
        assertTrue("${alice.largestSent()}", alice.largestSent() <= 262_144)
        // Tried again with a later file.
        alice.now += 11 * 60_000
        alice.runtime.transfers.checkPacketSize(alice.conversationId(bob))
        assertEquals(1_048_576, alice.limits.sendingBytes())
    }

    @Test
    fun mobileDataIsNotSpentOnTheCheck() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.asInstalled()
        alice.metered = true
        val before = alice.submitted.size
        alice.runtime.transfers.checkPacketSize(alice.conversationId(bob), 1_000_000)
        assertEquals(before, alice.submitted.size)
        // A file that only fits larger packets cannot go without it.
        val huge = 2_000_000_000L
        val source = java.io.File.createTempFile("huge", ".bin").apply { deleteOnExit() }
        java.io.RandomAccessFile(source, "rw").use { it.setLength(huge) }
        val sent = alice.runtime.transfers.send(alice.conversationId(bob), UUID.randomUUID(), "huge", "a/b", source) { null }
        assertEquals(ErrorCode.Temporary, (sent as Admission.Rejected).error.code)
        alice.runtime.transfers.checkPacketSize(alice.conversationId(bob), huge)
        assertEquals(1_048_576, alice.limits.sendingBytes())
        source.delete()
        assertTrue(alice.runtime.transfers.plan()!!.limit.bytes > huge)
    }

    @Test
    fun twoSidesWithDifferentPacketSizesUseTheSmaller() = runBlocking {
        for ((mine, theirs) in listOf(256 to 1024, 1024 to 256)) {
            val (alice, bob) = connected()
            exchange(alice, bob)
            alice.setPacketKib(mine)
            bob.setPacketKib(theirs)
            alice.submitted.clear()
            val bytes = content(3_000_000)
            arrives(alice, bob, alice.transferTo(bob, bytes), bytes)
            assertTrue("$mine $theirs ${alice.largestSent()}", alice.largestSent() <= 262_144)
        }
    }

    @Test
    fun aTransferUnderWaySurvivesTheUpdateToLargerPackets() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val bytes = content(3_000_000)
        alice.afterPieces(4) { alice.submitFailure = TransportFailure.Temporary }
        val id = alice.transferTo(bob, bytes)
        assertTrue(run(alice, bob, 20) { alice.now += 2_000; bob.now += 2_000; bob.moved(id) > 0 })
        assertNotEquals("Done", bob.state(id))
        alice.whileSubmitting = null
        alice.submitFailure = null
        val chunk = alice.chat.transferDao().byId(id.toString()).single().chunkSize
        for (node in listOf(alice, bob)) {
            node.restart()
            node.asInstalled()
        }
        arrives(alice, bob, id, bytes)
        assertEquals(chunk, alice.chat.transferDao().byId(id.toString()).single().chunkSize)
        assertEquals(1, alice.chat.transferDao().all().size)
    }

    @Test
    fun aLimitLoweredDuringATransferOffersItAgainInSmallerPackets() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.setPacketKib(1024)
        bob.setPacketKib(1024)
        network.maxPacketBytes = 1_048_576
        val bytes = content(6_000_000)
        val waiting = alice.sendLarge(bob, content(700_000))
        alice.afterPieces(3) { network.maxPacketBytes = 262_144 }
        val first = alice.transferTo(bob, bytes)
        assertTrue(run(alice, bob) { alice.chat.transferDao().all().size == 3 })
        val again = UUID.fromString(
            alice.chat.transferDao().all().single { it.transferId !in setOf(first.toString(), waiting.toString()) }.transferId,
        )
        assertTrue(run(alice, bob) { bob.state(again) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), again)
        arrives(alice, bob, again, bytes)
        assertEquals("Cancelled", alice.state(first))
        assertEquals("not cut yet, so it needs no new offer", "Offered", alice.state(waiting))
    }

    @Test
    fun aFileRefusedAsOnePacketGoesAgainInPieces() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        alice.setPacketKib(1024)
        network.maxPacketBytes = 262_144
        val bytes = content(500_000)
        val id = alice.sendFile(bob, bytes)
        // Our own copy, as the engine keeps it.
        val contact = alice.chat.installationDao().contact(alice.contactId(bob))!!
        alice.chat.fileDao().save(
            FileTransferEntity(
                bob.identity, alice.identity, id.toString(), contact.conversationId, contact.relationshipId!!, "data.bin",
                "application/octet-stream", bytes.size.toLong(), "x", alice.runtime.files.write(bytes), null, alice.now,
            ),
        )
        assertTrue(run(alice, bob) { alice.chat.transferDao().all().size == 1 })
        val again = UUID.fromString(alice.chat.transferDao().all().single().transferId)
        assertTrue(run(alice, bob) { bob.state(again) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), again)
        arrives(alice, bob, again, bytes)
        val old = alice.sent(bob, id)
        assertEquals("TRANSFER_PacketSize", old.failureReason)
        assertEquals(false, old.retryable)
        repeat(3) { exchange(alice, bob) }
        assertEquals("once", 1, alice.chat.transferDao().all().size)
    }

    @Test
    fun crashesBetweenStoringAndAcknowledgingLoseNothing() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val bytes = content(2_000_000)
        val id = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        bob.loseAcks = true
        assertTrue(run(alice, bob) { bob.chat.transferDao().byId(id.toString()).single().validatedCount > 0 })
        bob.restart()
        alice.loseAcks = true
        repeat(3) { alice.runtime.sync(); bob.runtime.sync() }
        bob.restart()
        alice.restart()
        bob.loseAcks = false
        alice.loseAcks = false
        assertTrue("${alice.state(id)} ${bob.state(id)}", run(alice, bob, 120) { alice.state(id) == "Done" && bob.state(id) == "Done" })
        assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, id)!!.localName!!)!!.readBytes())
        assertEquals(1, bob.history(alice).count { it.messageId == id.toString() })
    }

    // Codex review of 0.25.1

    private fun framesTo(sender: Node, receiver: Node) =
        sender.submitted.count { it.to == receiver.endpoint && it.base64Body.length > 10_000 }

    /** A transfer under way whose next packets the server does not take. */
    private suspend fun stuckFrames(): Triple<Node, Node, UUID> {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val id = alice.sendLarge(bob, content(900_000))
        assertTrue(run(alice, bob) { bob.state(id) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        // The server stops taking packets once the first piece is through; the next one stays waiting.
        var refused = -1
        alice.whileSubmitting = {
            if (refused < 0 && alice.submitted.last().base64Body.length > 10_000) {
                alice.submitFailure = TransportFailure.Temporary
                refused = alice.submitted.size
            }
        }
        assertTrue(run(alice, bob, 40) {
            alice.now += 20_000
            bob.now += 20_000
            refused >= 0 && alice.submitted.size > refused
        })
        alice.whileSubmitting = null
        alice.submitFailure = null
        return Triple(alice, bob, id)
    }

    private suspend fun laterFrames(alice: Node, bob: Node): Int {
        val before = framesTo(alice, bob)
        repeat(5) { alice.now += 60_000; alice.runtime.transfers.pump() }
        return framesTo(alice, bob) - before
    }

    @Test
    fun noWaitingFramePacketIsSentAfterABlock() = runBlocking {
        val (alice, bob, _) = stuckFrames()
        alice.runtime.lifecycle.setBlocked(alice.contactId(bob), true)
        assertEquals(0, laterFrames(alice, bob))
    }

    @Test
    fun noWaitingFramePacketIsSentAfterACancel() = runBlocking {
        val (alice, bob, id) = stuckFrames()
        assertTrue(alice.runtime.transfers.cancel(alice.conversationId(bob), id))
        assertEquals(0, laterFrames(alice, bob))
    }

    @Test
    fun noWaitingFramePacketIsSentWhilePaused() = runBlocking {
        val (alice, bob, id) = stuckFrames()
        assertTrue(alice.runtime.transfers.pause(alice.conversationId(bob), id, true))
        assertEquals(0, laterFrames(alice, bob))
        assertTrue(alice.runtime.transfers.pause(alice.conversationId(bob), id, false))
        assertTrue(run(alice, bob, 120) { alice.now += 2_000; bob.now += 2_000; bob.state(id) == "Done" })
    }

    @Test
    fun aCancelThatArrivesBeforeItsOfferStillCancels() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val id = alice.sendLarge(bob, content(500_000))
        alice.runtime.sync()
        val offer = synchronized(network) {
            network.inboxes.getValue(bob.endpoint).toList().also { network.inboxes.getValue(bob.endpoint).clear() }
        }
        assertTrue(offer.isNotEmpty())
        // The offer reached the server before the cancel; only the order of arrival differs.
        alice.runtime.transfers.cancel(alice.conversationId(bob), id)
        alice.runtime.sync()
        bob.runtime.sync()
        synchronized(network) { network.inboxes.getValue(bob.endpoint).addAll(offer) }
        bob.runtime.sync()
        bob.runtime.transfers.pump()
        assertTrue(bob.state(id).toString(), bob.state(id) != "Offered")
        assertTrue(bob.history(alice).none { it.messageId == id.toString() })
    }

    @Test
    fun anOfferOverTheLimitLeavesNoUnusableEntry() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val ids = (1..22).map { alice.sendLarge(bob, content(150_000 + it)) }
        repeat(8) { exchange(alice, bob) }
        val shown = bob.history(alice).map { it.messageId }.toSet()
        assertEquals(20, shown.size)
        assertTrue(ids.filter { it.toString() in shown }.all { bob.state(it) == "Offered" })
        assertTrue("the sender hears", ids.filter { it.toString() !in shown }.all { alice.state(it) == "Cancelled" })
    }

    @Test
    fun aDownloadStopsWhenTheSpaceForFilesIsGone() = runBlocking {
        val (alice, bob) = connected()
        val id = partly(alice, bob, content(20_000_000))
        bob.space = 0
        suspend fun later() = run(alice, bob, 20) { alice.now += 2_000; bob.now += 2_000; false }
        later()
        val kept = bob.moved(id)
        later()
        assertEquals(kept, bob.moved(id))
        assertTrue(bob.record(id).pausedByUser)
        bob.space = Long.MAX_VALUE
        assertTrue(bob.runtime.transfers.pause(bob.conversationId(alice), id, false))
        assertTrue(run(alice, bob, 200) { alice.now += 2_000; bob.now += 2_000; bob.state(id) == "Done" })
    }

    @Test
    fun spaceAlreadyPromisedIsAddedWithoutOverflow() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        val first = alice.sendLarge(bob, content(500_000))
        val second = alice.sendLarge(bob, content(500_001))
        assertTrue(run(alice, bob) { bob.state(first) == "Offered" && bob.state(second) == "Offered" })
        bob.chat.supportDatabase().execSQL(
            "UPDATE chunk_transfer SET size = ? WHERE transferId = ?", arrayOf<Any>(Long.MAX_VALUE - 10, first.toString()),
        )
        bob.chat.supportDatabase().execSQL(
            "UPDATE chunk_transfer SET state = 'Accepted', ref = 'r-x' WHERE transferId = ?", arrayOf<Any>(first.toString()),
        )
        bob.space = 1_000_000_000
        assertTrue(bob.runtime.transfers.download(bob.conversationId(alice), second) is Admission.Rejected)
    }

}
