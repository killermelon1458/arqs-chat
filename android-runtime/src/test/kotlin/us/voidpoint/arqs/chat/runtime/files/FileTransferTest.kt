package us.voidpoint.arqs.chat.runtime.files

import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.limits.LimitValues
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
        assertEquals("avatar1,file1,pause1,tacr1", bob.chat.installationDao().contact(bob.contactId(alice))!!.features)
        // Bob has no name, so its features travel alone and no name appears.
        assertEquals("avatar1,file1,pause1,tacr1", alice.chat.installationDao().contact(alice.contactId(bob))!!.features)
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

    @Test
    fun aPacketSettingTheServerRefusesFallsBackAndSendsTheFileAgain() = runBlocking {
        val (alice, bob) = connected()
        exchange(alice, bob)
        network.maxPacketBytes = 262_144
        alice.setPacketKib(1024)
        bob.setPacketKib(1024)
        val bytes = content(3_000_000)
        val first = alice.sendLarge(bob, bytes)
        assertTrue(run(alice, bob) { bob.state(first) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), first)
        assertTrue(run(alice, bob) { alice.chat.transferDao().all().size == 2 })
        assertEquals(1024 * 1024L, alice.limits.refusedPacketBytes)
        val again = UUID.fromString(alice.chat.transferDao().all().single { it.transferId != first.toString() }.transferId)
        assertTrue(run(alice, bob) { bob.state(again) == "Offered" })
        bob.runtime.transfers.download(bob.conversationId(alice), again)
        assertTrue("${alice.state(again)} ${bob.state(again)}", run(alice, bob, 120) { bob.state(again) == "Done" })
        assertArrayEquals(bytes, bob.runtime.files.file(bob.received(alice, again)!!.localName!!)!!.readBytes())
        assertEquals("Cancelled", alice.state(first))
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
}
