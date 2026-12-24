package us.voidpoint.arqs.chat.runtime.lifecycle

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleEngine
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.acceptance.InboundAcceptor
import us.voidpoint.arqs.chat.runtime.pairing.FakeRelay
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.TEST_ORIGIN
import us.voidpoint.arqs.chat.runtime.pairing.TestParty
import us.voidpoint.arqs.chat.runtime.pairing.ok
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.store.RelationshipState

/** Lifecycle actions against real pairing, E2EE and inbound acceptance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class LifecyclePairingTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)
    private val contact = UUID.randomUUID().toString()
    private val conversation = UUID.randomUUID().toString()
    private val unrelated = RouteLink(UUID.randomUUID(), bob.transport!!.endpoint, UUID.randomUUID(), true)

    @After fun tearDown() { alice.close(); bob.close() }

    /** Both approve and Bob publishes Alice; no route work has run. */
    private fun paired(): Pair<PairingSession, PairingSession> {
        relay.links += unrelated
        val start = alice.startRouted()
        val bobPaired = bob.approve(bob.import(alice.export(start)), alice)
        val alicePaired = alice.approve(alice.import(bob.export(bobPaired)), bob)
        bob.chatStore.inTransaction {
            bob.chatStore.installationDao().insertContact(
                ContactEntity(
                    contact, alice.identity, alice.identity, bobPaired.relationshipId!!.toHex(), conversation, null,
                    0, null, null, Trust.Verified, false, false, PairingState.Paired, 1, 1, null,
                ),
            )
            bob.chatStore.installationDao().insertConversation(
                ConversationEntity(conversation, contact, null, null, 0, false, null, 1),
            )
            bob.chatStore.transportDao().insertServer(
                ServerEntity(
                    origin = TEST_ORIGIN, enrollmentMode = ServerEnrollmentMode.Public,
                    enrollmentState = ServerState.Active, credentialRef = "ref", nodeEndpoint = null,
                    defaultEndpoint = null, activeKey = TEST_ORIGIN, createdAtMs = 1, updatedAtMs = 1,
                    retiredAtMs = null,
                ),
            )
        }
        return bobPaired to alicePaired
    }

    private fun engine(
        sessionsAvailable: () -> Boolean = { true },
        clock: () -> Long = System::currentTimeMillis,
    ) = LifecycleEngine(
        RoomLifecycleStore(bob.chatStore),
        E2eeTrustRevoker(bob.e2ee),
        PairingRouteSessions { bob.coordinator.takeIf { sessionsAvailable() } },
        { bob.transport },
        { _, _ -> false },
        { _, _, _ -> Admission.Accepted(Unit) },
        clock,
    )

    private fun route() = bob.chatStore.transportDao().activeRoute(contact)

    private fun relationshipStates() = bob.e2ee.relationships().map { it.state }

    private fun envelope(session: PairingSession): ByteArray {
        val event = ChatEvent(UUID.randomUUID(), Instant.now(), ChatContent.Text("hi", null))
        val bytes = (createChatCodec().encode(event, CodecLimits(4_096, 4)) as CodecResult.Value).value
        return alice.e2ee.seal(session.relationshipId!!, bytes).envelopeBytes()
    }

    private fun deliver(envelope: ByteArray) = InboundAcceptor(bob.chatStore, bob.e2ee, bob.transport!!.endpoint)
        .accept(envelope, PacketRoute(alice.transport!!.endpoint, bob.transport.endpoint))

    @Test fun disconnectGivesUpAPendingRouteSoItCannotBePromotedLater() {
        val (bobPaired, _) = paired()
        engine().disconnect(contact)
        assertTrue(bob.session(bobPaired).routeAbandoned)
        assertTrue(bob.routeResult(bobPaired) is PairingResult.Rejected)
        assertEquals(0, bob.transport!!.redeemCalls)
        assertNull(route())
        assertEquals(listOf(RelationshipState.ACTIVE), relationshipStates())
    }

    @Test fun aPendingRouteRecordedBeforeACrashIsGivenUpOnRecovery() = runBlocking {
        val (bobPaired, _) = paired()
        engine(sessionsAvailable = { false }).disconnect(contact)
        bob.restart()
        assertTrue(bob.session(bobPaired).needsRoute())
        engine().recover()
        assertTrue(bob.routeResult(bobPaired) is PairingResult.Rejected)
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(unrelated), relay.links)
    }

    @Test fun aDisconnectDuringRedemptionRejectsThePromotionAndRevokesTheNewLink() = runBlocking {
        val (bobPaired, _) = paired()
        bob.transport!!.onRedeem = { engine().disconnect(contact) }
        assertTrue(bob.routeResult(bobPaired) is PairingResult.Rejected)
        assertNull(route())
        engine().runCleanup()
        assertEquals(listOf(unrelated), relay.links)
        assertEquals(Route.Missing, bob.session(bobPaired).route)
    }

    @Test fun anUnreadableSessionStallsCleanupOnlyUntilItIsQuarantined() = runBlocking {
        val damaged = bob.start(PairingMode.IdentityOnly).id.value.toString()
        val (bobPaired, _) = paired()
        bob.routeResult(bobPaired).ok()
        val bytes = bob.protector.wrap("not a session".toByteArray(), damaged.toByteArray())
        bob.chatStore.inTransaction {
            bob.chatStore.pairingSessionDao().saveSession(PairingSessionEntity(damaged, bytes))
        }
        var now = System.currentTimeMillis()
        val engine = engine(clock = { now })
        engine.disconnect(contact)
        assertTrue(engine.runCleanup() > 0)

        assertTrue(bob.coordinator.quarantineSession(damaged) is Admission.Accepted)
        now += 7L * 24 * 60 * 60 * 1000
        assertEquals(0, engine.runCleanup())
        assertEquals(listOf(unrelated), relay.links)
    }

    @Test fun disconnectRevokesOnlyThisRelationshipsLink() = runBlocking {
        val (bobPaired, alicePaired) = paired()
        assertEquals(Route.Active, bob.routeResult(bobPaired).ok().route)
        val message = envelope(alicePaired)
        engine().disconnect(contact)
        assertEquals(InboundDisposition.Release(AckReason.Rejected), deliver(message))
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(unrelated), relay.links)
    }

    @Test fun removeRevokesTrustAndLaterTrafficIsRejected() = runBlocking {
        val (bobPaired, alicePaired) = paired()
        bob.routeResult(bobPaired).ok()
        val message = envelope(alicePaired)
        engine().remove(contact, deleteHistory = true)
        assertEquals(InboundDisposition.Release(AckReason.Rejected), deliver(message))
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(RelationshipState.REVOKED), relationshipStates())
        assertEquals(listOf(unrelated), relay.links)
    }

    @Test fun blockRejectsImmediatelyAndAfterRevocation() = runBlocking {
        val (bobPaired, alicePaired) = paired()
        bob.routeResult(bobPaired).ok()
        val before = envelope(alicePaired)
        engine().setBlocked(contact, true)
        assertEquals(listOf(RelationshipState.ACTIVE), relationshipStates())
        assertEquals(InboundDisposition.Release(AckReason.Rejected), deliver(before))
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(RelationshipState.REVOKED), relationshipStates())
        assertEquals(InboundDisposition.Release(AckReason.Rejected), deliver(envelope(alicePaired)))
        assertTrue(bob.chatStore.messageDao().history(conversation).isEmpty())
        assertEquals(listOf(unrelated), relay.links)
    }
}
