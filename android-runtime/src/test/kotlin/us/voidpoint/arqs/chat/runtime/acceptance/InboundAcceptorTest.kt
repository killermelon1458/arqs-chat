package us.voidpoint.arqs.chat.runtime.acceptance

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.CarrierEnvelope
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.InboundDispatcher
import us.voidpoint.arqs.chat.core.inbound.InboundLimits
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.inbound.PollReport
import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.pairing.GcmTestProtector
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.*
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.chat.core.lifecycle.CleanupJob
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.e2ee.DeferredEnvelopes
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.MonotonicTime
import us.voidpoint.arqs.e2ee.OpenResult
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.RelationshipId
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.IdentityHashMap
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class InboundAcceptorTest {

    private val codec = createChatCodec()
    private val parties = mutableListOf<Party>()

    /** Sender endpoint of each sealed envelope, as the carrier would report it. */
    private val sentFrom = IdentityHashMap<ByteArray, UUID>()

    private class TestClock : E2eeClock {
        var elapsedMs = 0L
        var reliable = true
        override fun isWallClockReliable() = reliable
        override fun wallMillis() = 1_700_000_000_000L + elapsedMs
        override fun monotonic() = MonotonicTime("test", elapsedMs * 1_000_000)
    }

    private inner class Party(
        private val config: E2eeConfig = CHAT_E2EE_CONFIG,
        private val clock: E2eeClock = E2eeClock.system(),
    ) {
        val endpoint: UUID = UUID.randomUUID()
        val fixture = StorageTestFixture()
        var store = fixture.open()
        val protector = GcmTestProtector()
        var now = 1_000_000L
        var e2ee = newE2ee()
        val identity = e2ee.initializeIdentity()
        var acceptor = newAcceptor()

        init { parties += this }

        private fun newE2ee() = ChatE2ee(
            ChatE2eeSecurityStore(store), protector, ApplicationContext.of(APPLICATION_CONTEXT),
            config, clock,
        )

        fun newAcceptor() = InboundAcceptor(store, e2ee, endpoint, nowMs = { now })

        /** Process death: reopened database and fresh engine over the same durable state. */
        fun restart() {
            store = fixture.reopen()
            e2ee = newE2ee()
            acceptor = newAcceptor()
        }

        fun publish(
            peer: Party,
            relationship: RelationshipId,
            blocked: Boolean = false,
            routed: Boolean = true,
        ) {
            if (routed) route(peer)
            val dao = store.installationDao()
            dao.insertContact(
                ContactEntity(
                    id = "contact-${peer.identity}", identityId = peer.identity, activeIdentityId = peer.identity,
                    relationshipId = relationship.toHex(), conversationId = conversationId(peer), peerName = null,
                    sharedNameRevision = 0, nickname = "local nickname", avatarRef = null, trust = Trust.Verified,
                    blocked = blocked, muted = false, pairingState = PairingState.Paired, createdAtMs = 1,
                    updatedAtMs = 1, retiredAtMs = null,
                ),
            )
            dao.insertConversation(
                ConversationEntity(
                    id = conversationId(peer), contactId = "contact-${peer.identity}", draft = "draft",
                    draftReplyToId = null, unreadCount = 0, muted = false, lastMessageAtMs = null, updatedAtMs = 1,
                ),
            )
        }

        fun route(peer: Party, status: RouteState = RouteState.Active) {
            val id = "route-${peer.identity}"
            store.transportDao().insertRoute(
                RouteEntity(
                    id = id, linkId = "link-${peer.identity}", contactId = "contact-${peer.identity}", serverId = 1,
                    localEndpoint = endpoint.toString(), remoteEndpoint = peer.endpoint.toString(), status = status,
                    generation = 0, activeKey = "contact-${peer.identity}", createdAtMs = 1, updatedAtMs = 1,
                    retiredAtMs = null,
                ),
            )
        }

        /** The evidence lifecycle leaves when the user disconnects. */
        fun disable(peer: Party, relationship: RelationshipId) {
            RoomLifecycleStore(store).schedule(
                CleanupJob(CleanupKind.RouteSessions, "contact-${peer.identity}", relationship.toHex()), 2,
            )
        }

        fun setRouteStatus(peer: Party, status: RouteState) {
            val active = store.transportDao().activeRoute("contact-${peer.identity}")!!
            store.transportDao().updateRoute(active.copy(status = status))
        }

        fun setBlocked(peer: Party, blocked: Boolean) {
            val contact = contactOf(peer)!!
            store.installationDao().updateContact(contact.copy(blocked = blocked))
        }

        fun contactOf(peer: Party) = store.installationDao().contact("contact-${peer.identity}")
        fun conversationId(peer: Party) = "conversation-${peer.identity}"
        fun history(peer: Party) = store.messageDao().history(conversationId(peer))
        fun receiptIntent(peer: Party, messageId: UUID) =
            store.outboxDao().receiptIntentFor(peer.identity, ReceiptKind.Delivered.name, messageId.toString())

        fun accept(envelope: ByteArray, from: UUID = sentFrom[envelope] ?: UUID.randomUUID(), to: UUID = endpoint) =
            acceptor.accept(envelope, PacketRoute(from, to))

        fun offer(envelope: ByteArray, opened: OpenResult) = e2ee.deferredEnvelopes().offer(envelope, opened)
    }

    @After fun tearDown() = parties.forEach { it.fixture.close() }

    /** [responder] accepts an invitation of [initiator]; both relationships are ACTIVE afterwards. */
    private fun pair(initiator: Party, responder: Party): RelationshipId {
        val accepted = respond(initiator, responder)
        val response = initiator.e2ee.inspectArtifact(accepted.second) as InspectedResponse
        initiator.e2ee.completePairing(response, PairingApproval.of(response.peerIdentityId))
        return accepted.first
    }

    private fun respond(initiator: Party, responder: Party): Pair<RelationshipId, String> {
        val created = initiator.e2ee.createInvitation()
        val invitation = responder.e2ee.inspectArtifact(created.text()) as InspectedInvitation
        val accepted = responder.e2ee.acceptInvitation(invitation, PairingApproval.of(invitation.peerIdentityId))
        return accepted.relationshipId to accepted.responseText()
    }

    private fun connected(): Triple<Party, Party, RelationshipId> {
        val alice = Party()
        val bob = Party()
        val relationship = pair(alice, bob)
        alice.publish(bob, relationship)
        return Triple(alice, bob, relationship)
    }

    private fun encode(content: ChatContent, id: UUID = UUID.randomUUID()): ByteArray =
        (codec.encode(ChatEvent(id, Instant.ofEpochMilli(5_000), content), CodecLimits(65_536, 8))
            as CodecResult.Value).value

    private fun Party.seal(relationship: RelationshipId, payload: ByteArray): ByteArray =
        e2ee.seal(relationship, payload).envelopeBytes().also { sentFrom[it] = endpoint }

    private fun text(id: UUID, body: String = "hello") = encode(ChatContent.Text(body, null), id)

    private val committed = InboundDisposition.Release(AckReason.Committed)
    private val rejected = InboundDisposition.Release(AckReason.Rejected)
    private val duplicate = InboundDisposition.Release(AckReason.Duplicate)
    private val held = InboundDisposition.Release(AckReason.DeferredCustody)

    @Test
    fun textCommitsMessageDedupReceiptIntentAndConversationTogether() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()

        assertEquals(committed, alice.accept(bob.seal(rel, text(id))))

        val message = alice.history(bob).single()
        assertEquals("hello", message.content)
        assertEquals(Direction.Incoming, message.direction)
        assertEquals(bob.identity, message.senderIdentityId)
        assertNotNull(alice.store.messageDao().dedup(alice.identity, bob.identity, id.toString()))
        assertEquals(ReceiptState.Pending, alice.receiptIntent(bob, id)!!.state)
        val conversation = alice.store.installationDao().conversation(alice.conversationId(bob))!!
        assertEquals(1, conversation.unreadCount)
        assertEquals("draft", conversation.draft)
    }

    @Test
    fun appFailureRollsBackReplayAndEveryAppWrite() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()
        val envelope = bob.seal(rel, text(id))
        val db = alice.store.supportDatabase()
        db.execSQL("CREATE TRIGGER fail_intent BEFORE INSERT ON receipt_intent BEGIN SELECT RAISE(ABORT, 'injected'); END")

        assertEquals(InboundDisposition.Retain(RetainReason.Transient), alice.accept(envelope))

        assertTrue(alice.history(bob).isEmpty())
        assertNull(alice.store.messageDao().dedup(alice.identity, bob.identity, id.toString()))
        assertEquals(0, alice.store.installationDao().conversation(alice.conversationId(bob))!!.unreadCount)
        db.execSQL("DROP TRIGGER fail_intent")
        // Committed, not Duplicate: the replay marker was rolled back with the app rows.
        assertEquals(committed, alice.accept(envelope))
        assertEquals(1, alice.history(bob).size)
    }

    @Test
    fun crashAfterCommitBeforeAckRecoversAsDuplicateWithoutSecondEffect() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()
        val envelope = bob.seal(rel, text(id))
        assertEquals(committed, alice.accept(envelope))

        alice.restart()

        assertEquals(duplicate, alice.accept(envelope))
        assertEquals(1, alice.history(bob).size)
        assertEquals(1, alice.store.installationDao().conversation(alice.conversationId(bob))!!.unreadCount)
    }

    @Test
    fun authenticatedDuplicateRearmsSentReceiptOnlyAfterSuppressionWindow() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()
        val envelope = bob.seal(rel, text(id))
        alice.accept(envelope)
        val sent = alice.receiptIntent(bob, id)!!.copy(state = ReceiptState.Sent, attemptCount = 3, updatedAtMs = alice.now)
        alice.store.outboxDao().updateReceiptIntent(sent)

        alice.now += 1_000
        assertEquals(duplicate, alice.accept(envelope))
        assertEquals(ReceiptState.Sent, alice.receiptIntent(bob, id)!!.state)

        alice.now += InboundAcceptor.RECEIPT_REARM_SUPPRESSION_MS
        assertEquals(duplicate, alice.accept(envelope))
        val rearmed = alice.receiptIntent(bob, id)!!
        assertEquals(ReceiptState.Pending, rearmed.state)
        assertEquals(0, rearmed.attemptCount)
        assertEquals(sent.id, rearmed.id)
    }

    @Test
    fun resealedSameLogicalMessageIsNotDuplicatedAndConflictingContentNeverOverwrites() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()
        alice.accept(bob.seal(rel, text(id)))

        assertEquals(committed, alice.accept(bob.seal(rel, text(id))))
        assertEquals(committed, alice.accept(bob.seal(rel, text(id, "changed"))))

        assertEquals("hello", alice.history(bob).single().content)
        assertEquals(1, alice.store.installationDao().conversation(alice.conversationId(bob))!!.unreadCount)
    }

    @Test
    fun twoContactsStayInTheirOwnConversationsEvenWithTheSameLogicalId() {
        val alice = Party()
        val bob = Party()
        val carol = Party()
        val withBob = pair(alice, bob)
        val withCarol = pair(alice, carol)
        alice.publish(bob, withBob)
        alice.publish(carol, withCarol)
        val id = UUID.randomUUID()

        assertEquals(committed, alice.accept(bob.seal(withBob, text(id, "from bob"))))
        assertEquals(committed, alice.accept(carol.seal(withCarol, text(id, "from carol"))))

        assertEquals("from bob", alice.history(bob).single().content)
        assertEquals("from carol", alice.history(carol).single().content)
        assertNotNull(alice.receiptIntent(bob, id))
        assertNotNull(alice.receiptIntent(carol, id))
    }

    @Test
    fun activeRelationshipWithoutPublishedContactIsNeverAcceptedUntilPublished() {
        val alice = Party()
        val bob = Party()
        val rel = pair(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))

        assertEquals(held, alice.accept(envelope))
        assertEquals(DeferredReport(retained = 1), alice.acceptor.reprocessDeferred())
        alice.restart()
        assertEquals(held, alice.accept(envelope))
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
        assertTrue(alice.history(bob).isEmpty())

        alice.publish(bob, rel)
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.history(bob).size)
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
        assertEquals(duplicate, alice.accept(envelope))
    }

    @Test
    fun blockedContactIsPermanentlyRejectedWithoutStorageOrReceipt() {
        val (alice, bob, rel) = connected()
        val first = bob.seal(rel, text(UUID.randomUUID()))
        assertEquals(committed, alice.accept(first))
        alice.setBlocked(bob, true)
        val id = UUID.randomUUID()
        val second = bob.seal(rel, text(id))

        assertEquals(rejected, alice.accept(second))
        assertEquals(rejected, alice.accept(first))
        alice.restart()
        assertEquals(rejected, alice.accept(second))
        assertEquals(1, alice.history(bob).size)
        assertNull(alice.receiptIntent(bob, id))
        assertNull(alice.store.messageDao().dedup(alice.identity, bob.identity, id.toString()))
    }

    @Test
    fun retiredContactIsRejectedButARepairedPeerAwaitsPublication() {
        val (alice, bob, rel) = connected()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        val contact = alice.contactOf(bob)!!
        alice.store.installationDao().retireContact(contact.id, 2, 2)

        assertEquals(rejected, alice.accept(envelope))

        // Retired under an earlier relationship: the new one is merely unpublished.
        alice.store.installationDao().updateContact(alice.contactOf(bob)!!.copy(relationshipId = "00".repeat(32)))
        assertEquals(held, alice.accept(envelope))
        // A block applies whatever the relationship.
        alice.store.installationDao().updateContact(alice.contactOf(bob)!!.copy(blocked = true))
        assertEquals(rejected, alice.accept(envelope))
        assertTrue(alice.history(bob).isEmpty())
    }

    @Test
    fun packetMustTravelTheContactsActiveRoute() {
        val (alice, bob, rel) = connected()
        val id = UUID.randomUUID()
        val envelope = bob.seal(rel, text(id))

        assertEquals(rejected, alice.accept(envelope, from = UUID.randomUUID()))
        assertEquals(rejected, alice.accept(envelope, to = UUID.randomUUID()))
        for (status in listOf(RouteState.Disconnected, RouteState.Revoked, RouteState.CleanupPending)) {
            alice.setRouteStatus(bob, status)
            assertEquals(status.name, rejected, alice.accept(envelope))
        }
        for (status in listOf(RouteState.Missing, RouteState.Pending)) {
            alice.setRouteStatus(bob, status)
            assertEquals(status.name, held, alice.accept(envelope))
        }
        assertNull(alice.receiptIntent(bob, id))
        alice.setRouteStatus(bob, RouteState.Active)
        assertEquals(committed, alice.accept(envelope))

        // Duplicate recovery checks the same binding.
        alice.store.outboxDao().updateReceiptIntent(
            alice.receiptIntent(bob, id)!!.copy(state = ReceiptState.Sent, updatedAtMs = 0),
        )
        assertEquals(rejected, alice.accept(envelope, from = UUID.randomUUID()))
        alice.setRouteStatus(bob, RouteState.Pending)
        assertEquals("already stored, so it need not wait", duplicate, alice.accept(envelope))
        alice.store.transportDao().retireRoute("route-${bob.identity}", 2, 2)
        assertEquals("a retired row alone awaits a route", duplicate, alice.accept(envelope))
        alice.disable(bob, rel)
        assertEquals(rejected, alice.accept(envelope))
        assertEquals(ReceiptState.Sent, alice.receiptIntent(bob, id)!!.state)
    }

    @Test
    fun stuckPacketsFromOneContactDoNotHideWhatOthersSent() {
        val (alice, bob, rel) = connected()
        alice.setRouteStatus(bob, RouteState.Pending)
        val carol = Party()
        val withCarol = pair(alice, carol)
        alice.publish(carol, withCarol)
        fun delivery(from: Party, envelope: ByteArray) = Delivery(
            UUID.randomUUID(),
            CarrierPacket(
                UUID.randomUUID(), from.endpoint, alice.endpoint, 1, Base64.getEncoder().encodeToString(envelope),
                CarrierEnvelope.REQUIRED_HEADERS, null,
            ),
        )
        // A text of Alice's own, which the receipt at the very end is about.
        val sent = UUID.randomUUID()
        alice.store.messageDao().insertMessage(
            MessageEntity(
                messageId = sent.toString(), conversationId = alice.conversationId(carol),
                recipientIdentityId = carol.identity, senderIdentityId = alice.identity, direction = Direction.Outgoing,
                contentType = "text.v1", content = "out", contentDigest = "d", replyToId = null,
                senderTimestampMs = 1, evidence = Evidence.ServerAccepted, sendStatus = SendStatus.ConfirmationUnknown,
                retryable = true, failureReason = "uncertain", acceptedAtMs = 1, updatedAtMs = 1,
            ),
        )
        // More than the largest batch, all ahead of the other contact's text and receipt.
        val queue = (1..9).mapTo(mutableListOf()) { delivery(bob, bob.seal(rel, text(UUID.randomUUID(), "stuck $it"))) }
        queue += delivery(carol, carol.seal(withCarol, text(UUID.randomUUID())))
        queue += delivery(
            carol,
            carol.seal(withCarol, encode(ChatContent.Receipt(sent, ChatContent.Receipt.Kind.Delivered))),
        )
        val transport = QueueTransport(queue)
        val dispatcher = InboundDispatcher(transport, alice.acceptor, InboundLimits(maxBatch = 8, initialBatch = 4))

        repeat(10) { poll(dispatcher) }

        assertEquals(2, alice.history(carol).size)
        assertEquals(Evidence.PeerAccepted, alice.history(carol).single { it.direction == Direction.Outgoing }.evidence)
        assertTrue(transport.queue.isEmpty())
        assertEquals(DeferredStatus(pending = 9), alice.acceptor.deferredStatus())
        alice.restart()
        alice.setRouteStatus(bob, RouteState.Active)
        assertEquals(DeferredReport(accepted = 9), alice.acceptor.reprocessDeferred())
        assertEquals(9, alice.history(bob).size)
    }

    @Test
    fun publishedContactWithoutARouteKeepsThePacketQueued() {
        val alice = Party()
        val bob = Party()
        val rel = pair(alice, bob)
        alice.publish(bob, rel, routed = false)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))

        assertEquals(held, alice.accept(envelope))
        assertTrue(alice.history(bob).isEmpty())

        alice.route(bob)
        assertEquals(committed, alice.accept(envelope))
    }

    /** An inbox without a cursor: every poll returns the oldest unacknowledged deliveries. */
    private class QueueTransport(val queue: MutableList<Delivery>) : TransportPort {
        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> =
            TransportResult.Ok(queue.take(limit))
        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> {
            queue.removeAll { it.id == deliveryId }
            return TransportResult.Ok(Unit)
        }
        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> = error("unused")
        override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = error("unused")
        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = error("unused")
        override suspend fun listLinks(): TransportResult<List<RouteLink>> = error("unused")
        override suspend fun revokeLink(id: UUID): TransportResult<Unit> = error("unused")
    }

    private fun poll(dispatcher: InboundDispatcher): PollReport = kotlinx.coroutines.runBlocking { dispatcher.pollOnce(0) }

    @Test
    fun blockedAndRetiredSendersDoNotStarveTheQueueHead() {
        val (alice, bob, rel) = connected()
        val carol = Party()
        val withCarol = pair(alice, carol)
        alice.publish(carol, withCarol, blocked = true)
        val dave = Party()
        val withDave = pair(alice, dave)
        alice.publish(dave, withDave)
        alice.store.installationDao().retireContact(alice.contactOf(dave)!!.id, 2, 2)
        val stranger = Party()
        val withStranger = pair(alice, stranger)

        fun delivery(from: Party, envelope: ByteArray) = Delivery(
            UUID.randomUUID(),
            CarrierPacket(
                UUID.randomUUID(), from.endpoint, alice.endpoint, 1, Base64.getEncoder().encodeToString(envelope),
                CarrierEnvelope.REQUIRED_HEADERS, null,
            ),
        )
        val waiting = delivery(stranger, stranger.seal(withStranger, text(UUID.randomUUID())))
        val fromCarol = carol.seal(withCarol, text(UUID.randomUUID()))
        val fromDave = dave.seal(withDave, text(UUID.randomUUID()))
        val queue = mutableListOf(waiting)
        repeat(100) {
            queue += delivery(carol, fromCarol)
            queue += delivery(dave, fromDave)
        }
        queue += delivery(bob, bob.seal(rel, text(UUID.randomUUID())))
        val transport = QueueTransport(queue)
        val dispatcher = InboundDispatcher(transport, alice.acceptor)

        repeat(20) { poll(dispatcher) }

        assertEquals(1, alice.history(bob).size)
        // The unpublished peer's packet moved to app custody; nothing is left on the server.
        assertTrue(waiting !in transport.queue && transport.queue.isEmpty())
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun contactMustBeVerifiedAndBoundToTheSameRelationship() {
        val (alice, bob, rel) = connected()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        val good = alice.contactOf(bob)!!
        alice.store.installationDao().updateContact(good.copy(trust = Trust.ReplacementRequired))
        assertEquals(held, alice.accept(envelope))
        // A contact still on an earlier relationship: the new one awaits publication.
        alice.store.installationDao().updateContact(good.copy(relationshipId = "00".repeat(32)))
        assertEquals(held, alice.accept(envelope))
        assertTrue(alice.history(bob).isEmpty())
        alice.store.installationDao().updateContact(good)
        assertEquals(committed, alice.accept(envelope))
    }

    @Test
    fun receiptsAdvanceOnlyTheIntendedPeersOutgoingMessageMonotonically() {
        val (alice, bob, rel) = connected()
        val carol = Party()
        val withCarol = pair(alice, carol)
        alice.publish(carol, withCarol)
        val id = UUID.randomUUID()
        alice.store.messageDao().insertMessage(
            MessageEntity(
                messageId = id.toString(), conversationId = alice.conversationId(bob),
                recipientIdentityId = bob.identity, senderIdentityId = alice.identity, direction = Direction.Outgoing,
                contentType = "text.v1", content = "out", contentDigest = "d", replyToId = null,
                senderTimestampMs = 1, evidence = Evidence.ServerAccepted, sendStatus = SendStatus.ConfirmationUnknown,
                retryable = true, failureReason = "uncertain", acceptedAtMs = 1, updatedAtMs = 1,
            ),
        )
        fun sent() = alice.history(bob).single()
        fun receipt(kind: ChatContent.Receipt.Kind) = encode(ChatContent.Receipt(id, kind))

        assertEquals(committed, alice.accept(carol.seal(withCarol, receipt(ChatContent.Receipt.Kind.Read))))
        assertEquals(Evidence.ServerAccepted, sent().evidence)

        alice.accept(bob.seal(rel, receipt(ChatContent.Receipt.Kind.Read)))
        alice.accept(bob.seal(rel, receipt(ChatContent.Receipt.Kind.Delivered)))

        assertEquals(Evidence.Read, sent().evidence)
        assertEquals(SendStatus.Settled, sent().sendStatus)
        assertFalse(sent().retryable)
        assertNull(sent().failureReason)
        assertNull("no receipt of a receipt", alice.receiptIntent(bob, id))
    }

    @Test
    fun profileUpdatesSharedNameOnlyAndNeverRegresses() {
        val (alice, bob, rel) = connected()
        fun profile(revision: Long, name: String) =
            alice.accept(bob.seal(rel, encode(ChatContent.Profile(revision, name))))

        assertEquals(committed, profile(2, "Bob"))
        assertEquals(committed, profile(1, "Old"))
        assertEquals(committed, profile(2, "Conflicting"))

        val contact = alice.contactOf(bob)!!
        assertEquals("Bob", contact.peerName)
        assertEquals(2L, contact.sharedNameRevision)
        assertEquals("local nickname", contact.nickname)
    }

    @Test
    fun unsupportedAndInvalidContentIsConsumedOnceWithoutAppEffects() {
        val (alice, bob, rel) = connected()
        val unsupported = bob.seal(
            rel,
            """{"v":1,"type":"file.v9","id":"${UUID.randomUUID()}","created_at":"2026-01-01T00:00:00Z","content":{}}"""
                .toByteArray(),
        )
        val invalid = bob.seal(rel, "plain words".toByteArray())

        assertEquals(committed, alice.accept(unsupported))
        assertEquals(committed, alice.accept(invalid))
        assertEquals(duplicate, alice.accept(unsupported))

        assertTrue(alice.history(bob).isEmpty())
        assertTrue(alice.store.outboxDao().dueReceipts(Long.MAX_VALUE, 10).isEmpty())
    }

    @Test
    fun unauthenticatedBytesAreRejectedWithoutEffects() {
        val (alice, bob, rel) = connected()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        envelope[envelope.size - 1] = (envelope.last().toInt() xor 1).toByte()

        assertEquals(InboundDisposition.Release(AckReason.Rejected), alice.accept(envelope))
        assertTrue(alice.history(bob).isEmpty())
    }

    @Test
    fun deferredCiphertextSurvivesRestartAndIsAcceptedOnlyAfterPublication() {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        val id = UUID.randomUUID()
        val envelope = bob.seal(rel, text(id))

        assertEquals(held, alice.accept(envelope))
        assertEquals(held, alice.accept(envelope))
        assertEquals(1, alice.e2ee.deferredEnvelopes().quotaUsage())
        alice.restart()

        val inspected = alice.e2ee.inspectArtifact(response) as InspectedResponse
        alice.e2ee.completePairing(inspected, PairingApproval.of(inspected.peerIdentityId))
        assertEquals(DeferredReport(retained = 1), alice.acceptor.reprocessDeferred())
        assertTrue(alice.history(bob).isEmpty())

        alice.restart()
        alice.publish(bob, rel)
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.history(bob).size)
        assertNotNull(alice.receiptIntent(bob, id))
        assertEquals(0, alice.e2ee.deferredEnvelopes().quotaUsage())
    }

    @Test
    fun deferredCustodyIsBoundedAndNeverEvictsExistingEntries() {
        val alice = Party(E2eeConfig.builder().maxDeferredEntries(1).build())
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val first = bob.seal(rel, text(UUID.randomUUID()))
        assertEquals(InboundDisposition.Release(AckReason.DeferredCustody), alice.accept(first))

        assertEquals(
            InboundDisposition.Release(AckReason.Rejected),
            alice.accept(bob.seal(rel, text(UUID.randomUUID()))),
        )

        val entry = alice.e2ee.deferredEnvelopes().entries().single()
        assertTrue(entry.envelopeBytes().contentEquals(first))
    }

    @Test
    fun terminalDeferredAdmissionDecisionsAreAcknowledgedAsRejected() {
        for (decision in listOf(
            DeferredEnvelopes.Decision.REJECTED_EXPIRED,
            DeferredEnvelopes.Decision.REJECTED_QUOTA,
            DeferredEnvelopes.Decision.NOT_DEFERRABLE,
        )) {
            val alice = Party()
            val bob = Party()
            val (rel, _) = respond(alice, bob)
            alice.acceptor.deferralOffer = { _, _ -> decision }

            assertEquals(decision.name, rejected, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
            assertEquals(0, alice.e2ee.deferredEnvelopes().quotaUsage())
        }
    }

    @Test
    fun invitationCancelledBeforeAdmissionIsTerminal() {
        val alice = Party()
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        alice.acceptor.deferralOffer = { bytes, opened ->
            alice.e2ee.cancelInvitation(alice.e2ee.listInvitations().single().invitationId)
            alice.offer(bytes, opened)
        }

        assertEquals(rejected, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        assertEquals(0, alice.e2ee.deferredEnvelopes().quotaUsage())
    }

    @Test
    fun quotaFilledBeforeAdmissionIsTerminalAndKeepsTheExistingEntry() {
        val alice = Party(E2eeConfig.builder().maxDeferredEntries(1).build())
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val other = bob.seal(rel, text(UUID.randomUUID()))
        var filled = false
        alice.acceptor.deferralOffer = { bytes, opened ->
            if (!filled) {
                filled = true
                assertEquals(DeferredEnvelopes.Decision.STORED, alice.offer(other, alice.e2ee.open(other)))
            }
            alice.offer(bytes, opened)
        }

        assertEquals(rejected, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        assertTrue(alice.e2ee.deferredEnvelopes().entries().single().envelopeBytes().contentEquals(other))
    }

    @Test
    fun pairingCompletedBeforeAdmissionIsReclassifiedInsteadOfRejected() {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        alice.acceptor.deferralOffer = { bytes, opened ->
            val inspected = alice.e2ee.inspectArtifact(response) as InspectedResponse
            alice.e2ee.completePairing(inspected, PairingApproval.of(inspected.peerIdentityId))
            alice.publish(bob, rel)
            alice.offer(bytes, opened)
        }

        assertEquals(committed, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        assertEquals(1, alice.history(bob).size)
    }

    @Test
    fun transientCustodyFailuresAreNotAcknowledged() {
        val alice = Party()
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        val unavailable = InboundDisposition.Retain(RetainReason.CustodyUnavailable)

        val db = alice.store.supportDatabase()
        db.execSQL(
            "CREATE TRIGGER fail_custody BEFORE INSERT ON arqs_e2ee_deferral " +
                "BEGIN SELECT RAISE(ABORT, 'injected'); END",
        )
        assertEquals(unavailable, alice.accept(envelope))
        db.execSQL("DROP TRIGGER fail_custody")

        alice.acceptor.deferralOffer = { _, _ -> throw E2eeException(ErrorCategory.STORAGE_FAILURE, "injected") }
        assertEquals(unavailable, alice.accept(envelope))
        assertEquals(0, alice.e2ee.deferredEnvelopes().quotaUsage())

        alice.restart()
        assertEquals(InboundDisposition.Release(AckReason.DeferredCustody), alice.accept(envelope))
    }

    /** App acceptance commits, then removal of the custody entry fails; the receipt intent is then lost. */
    private fun committedButStillInCustody(): Triple<Party, Party, UUID> {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        val id = UUID.randomUUID()
        alice.accept(bob.seal(rel, text(id)))
        val inspected = alice.e2ee.inspectArtifact(response) as InspectedResponse
        alice.e2ee.completePairing(inspected, PairingApproval.of(inspected.peerIdentityId))
        alice.publish(bob, rel)
        val db = alice.store.supportDatabase()
        db.execSQL(
            "CREATE TRIGGER fail_release BEFORE DELETE ON arqs_e2ee_deferral " +
                "BEGIN SELECT RAISE(ABORT, 'injected'); END",
        )

        assertEquals(DeferredReport(accepted = 1, failed = true), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.history(bob).size)
        assertEquals(1, alice.e2ee.deferredEnvelopes().quotaUsage())

        db.execSQL("DELETE FROM receipt_intent")
        alice.restart()
        alice.store.supportDatabase().execSQL("DROP TRIGGER fail_release")
        return Triple(alice, bob, id)
    }

    private fun assertRecoveredOnce(alice: Party, bob: Party, id: UUID) {
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
        assertEquals(ReceiptState.Pending, alice.receiptIntent(bob, id)!!.state)
        assertEquals(1, alice.history(bob).size)
        assertEquals(1, alice.store.installationDao().conversation(alice.conversationId(bob))!!.unreadCount)
        assertEquals(0, alice.e2ee.deferredEnvelopes().quotaUsage())
        assertEquals(DeferredReport(), alice.acceptor.reprocessDeferred())
    }

    @Test
    fun deferredDuplicateRecoversTheMissingReceiptIntentBeforeCustodyIsReleased() {
        val (alice, bob, id) = committedButStillInCustody()

        assertRecoveredOnce(alice, bob, id)
    }

    @Test
    fun failedReceiptRecoveryKeepsCustodyForTheNextPass() {
        val (alice, bob, id) = committedButStillInCustody()
        val db = alice.store.supportDatabase()
        db.execSQL(
            "CREATE TRIGGER fail_intent BEFORE INSERT ON receipt_intent BEGIN SELECT RAISE(ABORT, 'injected'); END",
        )

        assertEquals(DeferredReport(retained = 1, failed = true), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.e2ee.deferredEnvelopes().quotaUsage())

        db.execSQL("DROP TRIGGER fail_intent")
        assertRecoveredOnce(alice, bob, id)
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun complete(party: Party, response: String) {
        val inspected = party.e2ee.inspectArtifact(response) as InspectedResponse
        party.e2ee.completePairing(inspected, PairingApproval.of(inspected.peerIdentityId))
    }

    @Test
    fun oneFailingDeferredEntryDoesNotAbortThePass() {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        // Lowest digest first, so the failing entry precedes the others in any custody order.
        val sealed = List(3) { UUID.randomUUID() }.map { it to bob.seal(rel, text(it)) }
            .sortedBy { sha256(it.second) }
        sealed.forEach { assertEquals(held, alice.accept(it.second)) }
        complete(alice, response)
        alice.publish(bob, rel)
        val (failingId, failing) = sealed.first()
        assertEquals(committed, alice.accept(failing))
        val db = alice.store.supportDatabase()
        db.execSQL("DELETE FROM receipt_intent")
        db.execSQL(
            "CREATE TRIGGER fail_one BEFORE INSERT ON receipt_intent WHEN NEW.targetMessageId = '$failingId' " +
                "BEGIN SELECT RAISE(ABORT, 'injected'); END",
        )

        assertEquals(DeferredReport(accepted = 2, retained = 1, failed = true), alice.acceptor.reprocessDeferred())
        assertEquals(3, alice.history(bob).size)

        db.execSQL("DROP TRIGGER fail_one")
        assertEquals(DeferredReport(accepted = 3), alice.acceptor.reprocessDeferred())
        assertNotNull(alice.receiptIntent(bob, failingId))
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    @Test
    fun deferredEntryIsBoundToTheEndpointsItArrivedOn() {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        val id = UUID.randomUUID()
        assertEquals(held, alice.accept(bob.seal(rel, text(id)), from = UUID.randomUUID()))
        complete(alice, response)
        alice.publish(bob, rel)

        assertEquals(DeferredReport(rejected = 1), alice.acceptor.reprocessDeferred())

        assertTrue(alice.history(bob).isEmpty())
        assertNull(alice.receiptIntent(bob, id))
        assertEquals(DeferredStatus(refused = 1), alice.acceptor.deferredStatus())
    }

    /** A held envelope of a published contact whose only route row has been retired. */
    private fun heldWithARetiredRoute(): Triple<Party, Party, RelationshipId> {
        val alice = Party()
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        complete(alice, response)
        alice.publish(bob, rel)
        alice.store.transportDao().retireRoute("route-${bob.identity}", 2, 2)
        return Triple(alice, bob, rel)
    }

    @Test
    fun deferredEntrySurvivesReprocessingWhileItsContactAwaitsARoute() {
        val (alice, bob, _) = heldWithARetiredRoute()

        assertEquals(DeferredReport(retained = 1), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.e2ee.deferredEnvelopes().quotaUsage())

        alice.store.transportDao().insertRoute(
            RouteEntity(
                id = "new-route", linkId = "new-link", contactId = "contact-${bob.identity}", serverId = 1,
                localEndpoint = alice.endpoint.toString(), remoteEndpoint = bob.endpoint.toString(),
                status = RouteState.Active, generation = 1, activeKey = "contact-${bob.identity}",
                createdAtMs = 3, updatedAtMs = 3, retiredAtMs = null,
            ),
        )
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
        assertEquals(1, alice.history(bob).size)
    }

    @Test
    fun deferredEntryOfADisconnectedContactIsRefused() {
        val (alice, bob, rel) = heldWithARetiredRoute()
        alice.disable(bob, rel)

        assertEquals(DeferredReport(rejected = 1), alice.acceptor.reprocessDeferred())
        assertTrue(alice.history(bob).isEmpty())
        assertEquals(DeferredStatus(refused = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun custodyIsNotAcknowledgedUntilItsLossCanBeReported() {
        val alice = Party()
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        val db = alice.store.supportDatabase()
        db.execSQL("CREATE TRIGGER fail_ledger BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")

        assertEquals(InboundDisposition.Retain(RetainReason.CustodyUnavailable), alice.accept(envelope))

        db.execSQL("DROP TRIGGER fail_ledger")
        assertEquals(held, alice.accept(envelope))
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun deferredCustodyExpiresAfterADayAndTheLossIsReported() {
        val clock = TestClock()
        val alice = Party(E2eeConfig.defaults(), clock)
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val id = UUID.randomUUID()
        assertEquals(held, alice.accept(bob.seal(rel, text(id))))

        clock.elapsedMs = 24L * 3600 * 1000 - 1
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
        clock.elapsedMs += 1
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())

        alice.restart()
        assertEquals(DeferredReport(), alice.acceptor.reprocessDeferred())
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())
        assertNull(alice.receiptIntent(bob, id))
        assertNull(alice.store.messageDao().dedup(alice.identity, bob.identity, id.toString()))
        alice.acceptor.acknowledgeDeferredLosses()
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    @Test
    fun deferredByteQuotaRefusesWithoutEvictionAndReportsTheRefusal() {
        val alice = Party(E2eeConfig.builder().maxDeferredBytes(1_500).maxPayloadBytes(4_096).build())
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val first = bob.seal(rel, text(UUID.randomUUID()))
        assertEquals(held, alice.accept(first))
        val large = bob.seal(rel, text(UUID.randomUUID(), "x".repeat(1_500)))

        assertEquals(rejected, alice.accept(large))
        assertEquals(rejected, alice.accept(large))

        assertTrue(alice.e2ee.deferredEnvelopes().entries().single().envelopeBytes().contentEquals(first))
        assertEquals(DeferredStatus(pending = 1, refused = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun lossRecordsStayWithinTheTableQuotaWithoutLosingCounts() {
        val alice = Party(E2eeConfig.builder().maxDeferredEntries(1).build())
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))

        repeat(70) { assertEquals(rejected, alice.accept(bob.seal(rel, text(UUID.randomUUID())))) }

        assertEquals(DeferredStatus(pending = 1, refused = 70), alice.acceptor.deferredStatus())
        assertTrue(alice.store.transportDao().quarantineStats().count <= StorageLimits.MAX_QUARANTINE_ENTRIES)
    }

    @Test
    fun dismissingClearsOnlyTheLossesThatWereShown() {
        val clock = TestClock()
        val alice = Party(clock = clock)
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        clock.elapsedMs = day
        val first = alice.acceptor.deferredStatus()
        assertEquals(DeferredStatus(expired = 1), first)
        // A second is lost after the first was shown and before Dismiss is handled.
        val carol = Party()
        val (other, _) = respond(alice, carol)
        assertEquals(held, alice.accept(carol.seal(other, text(UUID.randomUUID()))))
        clock.elapsedMs = 2 * day
        assertEquals(DeferredStatus(expired = 2), alice.acceptor.deferredStatus())

        alice.acceptor.acknowledgeDeferredLosses(first.mark)

        val second = alice.acceptor.deferredStatus()
        assertEquals(DeferredStatus(expired = 1), second)
        // Dismissing the first warning again changes nothing.
        alice.acceptor.acknowledgeDeferredLosses(first.mark)
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())
        alice.acceptor.acknowledgeDeferredLosses(second.mark)
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    /** Codex's case for finding 6: the shown and the current counts match but name other losses. */
    @Test
    fun anOldDismissalDoesNotClearALossThatReplacedTheShownOne() {
        val store = Party().store
        var now = 10_000L
        val ledger = DeferredLedger(store) { now }
        ledger.refused("a".repeat(64))
        val shown = ledger.status()
        ledger.consumed("a".repeat(64))
        // The clock goes back before the next loss.
        now = 1L
        ledger.refused("b".repeat(64))

        ledger.acknowledgeLosses(shown.mark)

        assertEquals(DeferredStatus(refused = 1), ledger.status())
    }

    private val day = 24L * 3600 * 1000

    @Test
    fun completedPairingKeepsDeferredCiphertextForSevenDays() {
        val clock = TestClock()
        val alice = Party(clock = clock)
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        assertEquals(held, alice.accept(envelope))
        complete(alice, response)

        clock.elapsedMs = 7 * day - 1
        alice.restart()
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
        clock.elapsedMs += 1
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())
        assertTrue(alice.e2ee.deferredEnvelopes().entries().isEmpty())

        // The expired marker does not bar the same sealed bytes once the relationship exists.
        alice.publish(bob, rel)
        assertEquals(committed, alice.accept(envelope))
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    /** Library limit: an unconsumed invitation takes its deferred ciphertext with it. */
    @Test
    fun uncompletedPairingEndsCustodyWithItsInvitationAndReportsTheLoss() {
        val clock = TestClock()
        val alice = Party(clock = clock)
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))

        clock.elapsedMs = day - 1
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
        clock.elapsedMs += 1
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())
    }

    private fun unpublished(): Triple<Party, Party, RelationshipId> {
        val alice = Party()
        val bob = Party()
        return Triple(alice, bob, pair(alice, bob))
    }

    @Test
    fun unpublishedPeerPacketIsAcknowledgedOnlyOnceHeld() {
        val (alice, bob, rel) = unpublished()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        alice.sql("CREATE TRIGGER fail_hold BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")

        assertEquals(custodyUnavailable, alice.accept(envelope))

        alice.sql("DROP TRIGGER fail_hold")
        assertEquals(held, alice.accept(envelope))
    }

    @Test
    fun heldPacketWaitsForTheRouteAndIsReleasedAfterACrashedRemoval() {
        val (alice, bob, rel) = unpublished()
        val id = UUID.randomUUID()
        assertEquals(held, alice.accept(bob.seal(rel, text(id))))
        alice.publish(bob, rel, routed = false)
        alice.route(bob, RouteState.Pending)
        alice.restart()
        assertEquals(DeferredReport(retained = 1), alice.acceptor.reprocessDeferred())

        alice.setRouteStatus(bob, RouteState.Active)
        alice.sql("CREATE TRIGGER fail_remove BEFORE DELETE ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
        alice.sql("DROP TRIGGER fail_remove")
        alice.restart()
        assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())

        assertEquals(1, alice.history(bob).size)
        assertNotNull(alice.receiptIntent(bob, id))
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    @Test
    fun anAcceptedHeldMessageIsNeverCountedLostWhenItsRowCannotBeRemoved() {
        for (later in listOf("expiry", "blocked", "revoked")) {
            val (alice, bob, rel) = unpublished()
            assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
            alice.publish(bob, rel)
            alice.sql("CREATE TRIGGER fail_remove BEFORE DELETE ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")
            assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
            assertEquals(1, alice.store.transportDao().heldQuarantine().size)
            assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())

            when (later) {
                "expiry" -> alice.now += 8 * day
                "blocked" -> alice.setBlocked(bob, true)
                else -> alice.e2ee.revokeRelationship(rel)
            }
            alice.restart()
            assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
            alice.sql("DROP TRIGGER fail_remove")
            assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
            assertTrue(alice.store.transportDao().heldQuarantine().isEmpty())
            assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
            assertEquals(1, alice.history(bob).size)
        }
    }

    /** The contact has moved to a newer relationship, so the sender is unpublished again. */
    @Test
    fun aRedeliveredAcceptedPacketIsNeverHeldOrCountedLost() {
        for (failingStorage in listOf(false, true)) {
            val (alice, bob, rel) = connected()
            val envelope = bob.seal(rel, text(UUID.randomUUID()))
            assertEquals(committed, alice.accept(envelope))
            val contact = alice.contactOf(bob)!!
            alice.store.installationDao().updateContact(contact.copy(relationshipId = "newer"))
            if (failingStorage) {
                alice.sql("CREATE TRIGGER fail_hold BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")
            }

            assertEquals(duplicate, alice.accept(envelope))
            assertTrue(alice.store.transportDao().heldQuarantine().isEmpty())
            assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
        }
    }

    @Test
    fun heldCustodyIsCappedPerContactWithoutStarvingOthersAndRecordsEveryDrop() {
        val (alice, bob, rel) = unpublished()
        val carol = Party()
        val withCarol = pair(alice, carol)
        val cap = StorageLimits.MAX_HELD_ENTRIES_PER_RELATIONSHIP
        repeat(cap) { assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID())))) }
        val over = bob.seal(rel, text(UUID.randomUUID()))

        assertEquals(rejected, alice.accept(over))
        alice.restart()
        assertEquals(rejected, alice.accept(over))

        assertEquals(DeferredStatus(pending = cap, refused = 1), alice.acceptor.deferredStatus())
        assertEquals(held, alice.accept(carol.seal(withCarol, text(UUID.randomUUID()))))

        // The refused bytes stay acceptable: an early resend can reuse them.
        alice.publish(bob, rel)
        assertEquals(committed, alice.accept(over))
        assertEquals(DeferredReport(accepted = cap, retained = 1), alice.acceptor.reprocessDeferred())
        assertEquals(cap + 1, alice.history(bob).size)
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun heldCustodyExpiresAfterSevenDaysAndTheLossIsReported() {
        val (alice, bob, rel) = unpublished()
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))

        alice.now += 7 * day - 1
        assertEquals(DeferredStatus(pending = 1), alice.acceptor.deferredStatus())
        alice.now += 1
        alice.restart()
        assertEquals(DeferredStatus(expired = 1), alice.acceptor.deferredStatus())
        assertTrue(alice.store.transportDao().heldQuarantine().isEmpty())
        alice.publish(bob, rel)
        assertEquals(DeferredReport(), alice.acceptor.reprocessDeferred())
        assertTrue(alice.history(bob).isEmpty())
        alice.acceptor.acknowledgeDeferredLosses()
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
    }

    @Test
    fun heldPacketOfABlockedOrRevokedPeerIsDroppedAndRecorded() {
        for (revoke in listOf(false, true)) {
            val (alice, bob, rel) = unpublished()
            assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
            if (revoke) alice.e2ee.revokeRelationship(rel) else alice.publish(bob, rel, blocked = true)

            assertEquals(DeferredReport(rejected = 1), alice.acceptor.reprocessDeferred())
            assertEquals(DeferredStatus(refused = 1), alice.acceptor.deferredStatus())
            assertTrue(alice.store.transportDao().heldQuarantine().isEmpty())
        }
    }

    /** A resend of refused bytes is judged afresh: refusals leave no replay record. */
    @Test
    fun sameSealedBytesAreAcceptedAfterARefusalOnceItsCauseIsGone() {
        val (alice, bob, rel) = connected()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        alice.setBlocked(bob, true)
        assertEquals(rejected, alice.accept(envelope))
        alice.setBlocked(bob, false)
        assertEquals(committed, alice.accept(envelope))

        // Refused for deferral quota before the pairing completed.
        val carol = Party(E2eeConfig.builder().maxDeferredEntries(0).build())
        val dave = Party()
        val (early, response) = respond(carol, dave)
        val refused = dave.seal(early, text(UUID.randomUUID()))
        assertEquals(rejected, carol.accept(refused))
        complete(carol, response)
        carol.publish(dave, early)
        assertEquals(committed, carol.accept(refused))
    }
    private val custodyUnavailable = InboundDisposition.Retain(RetainReason.CustodyUnavailable)

    private fun Party.sql(statement: String) = store.supportDatabase().execSQL(statement)

    @Test
    fun refusalUnderAnUnusableClockIsRecordedBeforeTheAck() {
        val clock = TestClock()
        val alice = Party(clock = clock)
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        clock.reliable = false
        alice.sql("CREATE TRIGGER fail_ledger BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")

        assertEquals(custodyUnavailable, alice.accept(envelope))

        alice.sql("DROP TRIGGER fail_ledger")
        assertEquals(rejected, alice.accept(envelope))
        assertEquals(rejected, alice.accept(envelope))
        assertEquals(DeferredStatus(refused = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun redeliveryAgainstATerminalMarkerAfterAFailedLedgerWriteIsRecorded() {
        val clock = TestClock()
        val alice = Party(E2eeConfig.builder().defaultInvitationLifetimeMillis(3 * day).build(), clock)
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        alice.sql("CREATE TRIGGER fail_ledger BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")
        assertEquals(custodyUnavailable, alice.accept(envelope))
        clock.elapsedMs = day
        assertEquals(custodyUnavailable, alice.accept(envelope))
        assertTrue(alice.e2ee.deferredEnvelopes().entries().isEmpty())

        alice.sql("DROP TRIGGER fail_ledger")
        assertEquals(rejected, alice.accept(envelope))
        assertEquals(DeferredStatus(refused = 1), alice.acceptor.deferredStatus())
    }

    @Test
    fun fullLedgerOfStaleRowsIsReconciledAndTheWriteRetried() {
        val alice = Party()
        val bob = Party()
        val (rel, _) = respond(alice, bob)
        alice.store.inTransaction {
            repeat(63) {
                alice.store.addQuarantine(
                    QuarantineEntity(
                        "deferred:stale$it", byteArrayOf(0), 1, null, null, 1, 100, QuarantineState.Pending,
                        false, null, null,
                    ),
                    1,
                )
            }
        }

        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID()))))
        assertEquals(DeferredStatus(pending = 1, expired = 63), alice.acceptor.deferredStatus())
    }

    @Test
    fun routePendingDuplicateIsNeverReportedAsALoss() {
        for (reprocess in listOf(true, false)) {
            val clock = TestClock()
            val alice = Party(clock = clock)
            val bob = Party()
            val (rel, response) = respond(alice, bob)
            val envelope = bob.seal(rel, text(UUID.randomUUID()))
            assertEquals(held, alice.accept(envelope))
            complete(alice, response)
            alice.publish(bob, rel)
            // Committed, but the process stops before the ledger learns of it.
            alice.sql("CREATE TRIGGER fail_mark BEFORE UPDATE ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END")
            assertEquals(committed, alice.accept(envelope))
            alice.sql("DROP TRIGGER fail_mark")
            alice.setRouteStatus(bob, RouteState.Pending)

            if (reprocess) {
                assertEquals(DeferredReport(accepted = 1), alice.acceptor.reprocessDeferred())
            } else {
                assertEquals(duplicate, alice.accept(envelope))
                clock.elapsedMs = day
            }

            assertEquals("reprocess=$reprocess", DeferredStatus(), alice.acceptor.deferredStatus())
        }
    }

    @Test
    fun acknowledgedRefusalOfAHeldEntryIsNeverCountedAgain() {
        val clock = TestClock()
        val alice = Party(clock = clock)
        val bob = Party()
        val (rel, response) = respond(alice, bob)
        assertEquals(held, alice.accept(bob.seal(rel, text(UUID.randomUUID())), from = UUID.randomUUID()))
        complete(alice, response)
        alice.publish(bob, rel)
        assertEquals(DeferredReport(rejected = 1), alice.acceptor.reprocessDeferred())

        alice.acceptor.acknowledgeDeferredLosses()

        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
        assertEquals(DeferredReport(rejected = 1), alice.acceptor.reprocessDeferred())
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
        clock.elapsedMs = 7 * day
        assertEquals(DeferredStatus(), alice.acceptor.deferredStatus())
        // Only the ledger's counter row is left, which numbers later losses.
        assertEquals(1, alice.store.transportDao().quarantineStats().count)
    }

    @Test
    fun uninitializedIdentityRetainsAndIsNeverLatchedAsLost() {
        val fixture = StorageTestFixture()
        try {
            val store = fixture.open()
            store.installationDao().insertInstallation(installation())
            val e2ee = ChatE2ee(ChatE2eeSecurityStore(store), GcmTestProtector())
            val own = UUID.randomUUID()
            val acceptor = InboundAcceptor(store, e2ee, own)

            assertEquals(
                InboundDisposition.Retain(RetainReason.Transient),
                acceptor.accept(byteArrayOf(1), PacketRoute(UUID.randomUUID(), own)),
            )
            assertEquals(DeferredReport(failed = true), acceptor.reprocessDeferred())
            assertFalse(acceptor.identityLost())
            assertEquals(IdentityStatus.Available, store.installation()!!.identityStatus)
        } finally {
            fixture.close()
        }
    }

    private fun installation() = InstallationEntity(
        identityStatus = IdentityStatus.Available, enrollmentStatus = EnrollmentStatus.Active,
        displayName = null, avatarRef = null, displayNameRevision = 0, appearance = Appearance.System,
        accent = null, sendReadReceipts = false, notificationPreviews = false, activeServerId = null,
        updatedAtMs = 1,
    )

    @Test
    fun temporaryKeyUnavailabilityRetainsAndRecovers() {
        val (alice, bob, rel) = connected()
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        alice.restart()
        alice.protector.unwrapFailure = false

        assertEquals(InboundDisposition.Retain(RetainReason.Transient), alice.accept(envelope))

        alice.protector.unwrapFailure = null
        assertEquals(committed, alice.accept(envelope))
    }

    @Test
    fun permanentKeyLossIsTerminalDurableAndAcknowledgesNothing() {
        val (alice, bob, rel) = connected()
        alice.store.installationDao().insertInstallation(installation())
        val envelope = bob.seal(rel, text(UUID.randomUUID()))
        alice.restart()
        alice.protector.unwrapFailure = true

        assertEquals(InboundDisposition.IdentityLost, alice.accept(envelope))
        assertEquals(IdentityStatus.Lost, alice.store.installation()!!.identityStatus)
        assertTrue(alice.newAcceptor().identityLost())

        // Recovery is explicit: a working protector alone does not resume acceptance.
        alice.restart()
        alice.protector.unwrapFailure = null
        assertEquals(InboundDisposition.IdentityLost, alice.accept(envelope))
        assertEquals(InboundDisposition.IdentityLost, alice.accept(byteArrayOf(1)))
        assertEquals(DeferredReport(identityLost = true), alice.acceptor.reprocessDeferred())
        assertTrue(alice.history(bob).isEmpty())
    }
}
