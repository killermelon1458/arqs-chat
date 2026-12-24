package us.voidpoint.arqs.chat.runtime.outbound

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.outbound.OutboundSealer
import us.voidpoint.arqs.chat.core.outbound.SealResult
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.ReceiptState
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.store.KeyProtector

private val LOCAL = "11".repeat(32)
private val PEER = "22".repeat(32)
private const val RELATIONSHIP = "relationship"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class RoomOutboundTest {
    private val fixture = StorageTestFixture()
    private lateinit var chat: ChatStore
    private val conversation = UUID.randomUUID()
    private val contactId = UUID.randomUUID().toString()
    private val routeId = UUID.randomUUID().toString()
    private val from = UUID.randomUUID()
    private val to = UUID.randomUUID()
    private var now = 1_000_000L
    private val transport = Relay()
    private val sealer = OutboundSealer { _, payload -> SealResult.Sealed(byteArrayOf(9) + payload) }

    private class Relay : TransportPort {
        val submitted = mutableListOf<CarrierPacket>()
        var failure: TransportFailure? = null
        var interrupt = false
        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
            submitted += packet
            if (interrupt) throw CancellationException("process stopped")
            return failure?.let { TransportResult.Failed(it) }
                ?: TransportResult.Ok(SubmissionReceipt(Submission.Accepted, Instant.ofEpochSecond(900_000)))
        }

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = error("unused")
        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = error("unused")
        override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = error("unused")
        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = error("unused")
        override suspend fun listLinks(): TransportResult<List<RouteLink>> = error("unused")
        override suspend fun revokeLink(id: UUID): TransportResult<Unit> = error("unused")
    }

    @Before fun setUp() {
        chat = fixture.open()
        seed(PEER, RELATIONSHIP)
    }

    @After fun tearDown() = fixture.close()

    private fun seed(peer: String, relationship: String) = chat.inTransaction {
        chat.installationDao().insertConversation(
            ConversationEntity(conversation.toString(), contactId, null, null, 0, false, null, 1),
        )
        chat.installationDao().insertContact(
            ContactEntity(
                contactId, peer, peer, relationship, conversation.toString(), null, 0, null, null,
                Trust.Verified, false, false, PairingState.Paired, 1, 1, null,
            ),
        )
        chat.transportDao().insertServer(
            ServerEntity(
                1, "https://chat.example", ServerEnrollmentMode.Public, ServerState.Active, "ref",
                null, null, "active", 1, 1, null,
            ),
        )
        chat.transportDao().insertRoute(
            RouteEntity(
                routeId, UUID.randomUUID().toString(), contactId, 1, from.toString(), to.toString(),
                RouteState.Active, 1, contactId, 1, 1, null,
            ),
        )
    }

    private fun engine(seal: OutboundSealer = sealer) = OutboundEngine(
        RoomOutboundStore(chat, { LOCAL }), transport, seal, createChatCodec(), { now },
    )

    private fun send(engine: OutboundEngine, id: UUID = UUID.randomUUID()): UUID {
        val result = engine.send(SendText(id, ConversationId(conversation), "hello", null))
        assertEquals(Admission.Accepted(MessageId(id)), result)
        return id
    }

    private fun item(id: UUID) = chat.outboxDao().outboxDedupe(PEER, "Message", id.toString())!!
    private fun message(id: UUID) = chat.messageDao().message(PEER, LOCAL, id.toString())!!

    @Test fun admissionAndRetryAccountingSurviveReopen() = runBlocking {
        val id = send(engine())
        chat = fixture.reopen()
        assertEquals(Direction.Outgoing, message(id).direction)
        assertEquals(SendStatus.Queued, message(id).sendStatus)
        transport.failure = TransportFailure.Uncertain
        engine().drain()
        val first = chat.outboxDao().attempts(item(id).id).single()
        assertEquals(now + 86_400_000, first.retryDeadlineMs)
        assertEquals(604_800, first.requestedTtlSeconds)
        assertEquals("", first.rateTimesMs)

        chat = fixture.reopen()
        now = item(id).nextAttemptAtMs!!
        engine().drain()
        val retried = chat.outboxDao().attempts(item(id).id).single()
        assertEquals(1, retried.retryCount)
        assertEquals(now.toString(), retried.rateTimesMs)
        assertEquals(first.retryDeadlineMs, retried.retryDeadlineMs)
        assertEquals(first.packetId, retried.packetId)
        assertEquals(transport.submitted[0], transport.submitted[1])
        assertEquals(listOf(now), RoomOutboundStore(chat, { LOCAL }).rateTimesSince(now - 60_000))

        chat = fixture.reopen()
        transport.failure = null
        now = item(id).nextAttemptAtMs!!
        engine().drain()
        assertEquals(OutboxState.Sent, item(id).state)
        assertEquals(Evidence.ServerAccepted, message(id).evidence)
        assertEquals(900_000_000L, chat.outboxDao().attempts(item(id).id).single().serverExpiresAtMs)

        now = 900_000_001L
        assertEquals(1, engine().onPeerCommunication(PEER, RELATIONSHIP))
        chat = fixture.reopen()
        assertEquals(1, item(id).postExpiryCount)
        assertEquals(now, item(id).lastPostExpiryAtMs)
        assertEquals("PostExpiry", chat.outboxDao().attempts(item(id).id).last().origin)
    }

    @Test fun earlyResendIsNotGrantedAgainAfterReopen() {
        val id = send(engine())
        runBlocking { engine().drain() }
        now += 60_000
        assertEquals(1, engine().onPeerCommunication(PEER, RELATIONSHIP))
        chat = fixture.reopen()
        runBlocking { engine().drain() }
        chat = fixture.reopen()
        now += 2 * 86_400_000L
        assertTrue("within the server expiry", now < 900_000_000L)
        assertEquals(0, engine().onPeerCommunication(PEER, RELATIONSHIP))
        assertEquals(listOf("Initial", "Early"), chat.outboxDao().attempts(item(id).id).map { it.origin })
        assertEquals(1, item(id).postExpiryCount)
        assertEquals(transport.submitted[0].base64Body, transport.submitted[1].base64Body)
    }

    @Test fun interruptedSendingRowIsRecoveredAfterReopen() {
        val id = send(engine())
        transport.interrupt = true
        assertThrows(CancellationException::class.java) { runBlocking { engine().drain() } }
        chat = fixture.reopen()
        assertEquals(OutboxState.Sending, item(id).state)
        assertEquals(SendStatus.Sending, message(id).sendStatus)
        transport.interrupt = false
        now = item(id).nextAttemptAtMs!!
        runBlocking { engine().drain() }
        assertEquals(transport.submitted[0], transport.submitted[1])
        assertEquals(1, chat.outboxDao().attempts(item(id).id).single().retryCount)
        assertEquals(OutboxState.Sent, item(id).state)
    }

    @Test fun historyHoldsTextAndIdempotencyComparesTextAndReply() {
        val engine = engine()
        val id = UUID.randomUUID()
        val reply = MessageId(UUID.randomUUID())
        fun admit(text: String, to: MessageId?) =
            engine.send(SendText(id, ConversationId(conversation), text, to))
        assertEquals(Admission.Accepted(MessageId(id)), admit("hello", reply))
        now += 1_000
        assertEquals(Admission.Accepted(MessageId(id)), admit("hello", reply))
        assertTrue(admit("hello", null) is Admission.Rejected)
        assertTrue(admit("other", reply) is Admission.Rejected)
        assertEquals("hello", message(id).content)
        assertEquals(reply.value.toString(), message(id).replyToId)
        assertEquals(sha256Hex(item(id).payload!!), message(id).contentDigest)
    }

    @Test fun unreadableRowsDoNotStopTheDrain() = runBlocking {
        val bad = send(engine())
        now += 1
        val good = send(engine())
        chat.outboxDao().updateOutbox(item(bad).copy(routeId = null))
        chat.inTransaction {
            chat.recordReceiptIntentIfAbsent("broken", PEER, ReceiptKind.Delivered, "not-a-uuid", "x", now)
        }
        engine().drain(limit = 1)
        engine().drain(limit = 1)
        assertEquals(OutboxState.Sent, item(good).state)
        assertEquals(now + 300_000, item(bad).nextAttemptAtMs)
        assertEquals(ReceiptState.Failed, chat.outboxDao().receiptIntent("broken")!!.state)
    }

    private fun sha256Hex(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun receiptJoinsTheCallersTransactionAndRollsBackWithIt() {
        val engine = engine()
        val id = send(engine)
        runCatching {
            chat.inTransaction {
                assertTrue(engine.onDeliveryReceipt(PEER, id, read = false))
                error("acceptance failed")
            }
        }
        assertEquals(Evidence.Queued, message(id).evidence)
        assertEquals(OutboxState.Pending, item(id).state)
        assertTrue(engine.onDeliveryReceipt(PEER, id, read = false))
        assertEquals(Evidence.PeerAccepted, message(id).evidence)
        assertNull(item(id).payload)
    }

    @Test fun deletedMessagesStayDeleted() = runBlocking {
        val engine = engine()
        val id = send(engine)
        chat.messageDao().deleteMessage(PEER, LOCAL, id.toString())
        engine.drain()
        assertEquals(OutboxState.Terminal, item(id).state)
        assertNull(item(id).payload)
        assertTrue(transport.submitted.isEmpty())
    }

    @Test fun contactAndRouteStateGateAdmission() {
        fun refused(): ErrorCode {
            val result = engine().send(SendText(UUID.randomUUID(), ConversationId(conversation), "x", null))
            return (result as Admission.Rejected).error.code
        }
        val dao = chat.installationDao()
        val contact = dao.contact(contactId)!!
        dao.updateContact(contact.copy(trust = Trust.Unverified))
        assertEquals(ErrorCode.VerificationRequired, refused())
        dao.updateContact(contact.copy(blocked = true))
        assertEquals(ErrorCode.Blocked, refused())
        dao.updateContact(contact.copy(trust = Trust.ReplacementRequired))
        assertEquals(ErrorCode.ReplacementRequired, refused())
        dao.updateContact(contact.copy(trust = Trust.Revoked))
        assertEquals(ErrorCode.VerificationRequired, refused())
        dao.updateContact(contact.copy(relationshipId = null))
        assertEquals(ErrorCode.VerificationRequired, refused())
        dao.updateContact(contact)
        chat.transportDao().retireRoute(routeId, 2, 2)
        assertEquals(ErrorCode.RouteUnavailable, refused())
    }

    @Test fun receiptIntentIsHandedOffAndSettled() = runBlocking {
        chat.inTransaction {
            chat.recordReceiptIntentIfAbsent(
                "intent", PEER, ReceiptKind.Delivered, UUID.randomUUID().toString(), conversation.toString(), now,
            )
        }
        engine().drain()
        assertEquals(1, transport.submitted.size)
        assertEquals(ReceiptState.Sent, chat.outboxDao().receiptIntent("intent")!!.state)
    }

    private class TestKeyProtector : KeyProtector {
        private val entries = Collections.synchronizedMap(linkedMapOf<String, ByteArray>())
        override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val id = UUID.randomUUID().toString()
            entries[id] = plaintext.copyOf()
            return id.toByteArray(StandardCharsets.UTF_8)
        }

        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray =
            entries.getValue(String(wrapped, StandardCharsets.UTF_8))
    }

    @Test fun sealedPacketOpensForThePeerWithTheStoredProtectedBytes() = runBlocking {
        val peerFixture = StorageTestFixture()
        try {
            val local = ChatE2ee(ChatE2eeSecurityStore(chat), TestKeyProtector())
            val peer = ChatE2ee(ChatE2eeSecurityStore(peerFixture.open()), TestKeyProtector())
            local.initializeIdentity()
            val peerId = peer.initializeIdentity()
            val invitation = local.inspectArtifact(local.createInvitation().text()) as InspectedInvitation
            val accepted = peer.acceptInvitation(invitation, PairingApproval.of(invitation.peerIdentityId))
            val response = local.inspectArtifact(accepted.responseText()) as InspectedResponse
            val completed = local.completePairing(response, PairingApproval.of(response.peerIdentityId))
            val contact = chat.installationDao().contact(contactId)!!
            chat.installationDao().updateContact(
                contact.copy(
                    identityId = peerId, activeIdentityId = peerId,
                    relationshipId = completed.relationshipId.toHex(),
                ),
            )

            val engine = engine(E2eeOutboundSealer(local))
            val id = UUID.randomUUID()
            engine.send(SendText(id, ConversationId(conversation), "sealed hello", null))
            engine.drain()

            val envelope = Base64.getDecoder().decode(transport.submitted.single().base64Body)
            val opened = peer.open(envelope).verifiedMessage!!
            val stored = chat.messageDao().message(peerId, LOCAL, id.toString())!!
            assertEquals("sealed hello", stored.content)
            assertEquals(sha256Hex(opened.payload()), stored.contentDigest)
            val decoded = createChatCodec().decode(opened.payload(), CodecLimits(4_096, 4)) as CodecResult.Value
            assertEquals(id, decoded.value.id)

            assertEquals(SealResult.Permanent, E2eeOutboundSealer(local).seal("00".repeat(32), byteArrayOf(1)))
        } finally {
            peerFixture.close()
        }
    }
}
