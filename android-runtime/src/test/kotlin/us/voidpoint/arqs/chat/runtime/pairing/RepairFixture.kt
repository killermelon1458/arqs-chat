package us.voidpoint.arqs.chat.runtime.pairing

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.Verification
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
import us.voidpoint.arqs.chat.runtime.lifecycle.E2eeTrustRevoker
import us.voidpoint.arqs.chat.runtime.lifecycle.PairingRouteSessions
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.store.RelationshipState

/** Two trusted, published installations with a server record each, and the repair gate on. */
abstract class RepairFixture {
    internal val relay = FakeRelay()
    internal val alice = TestParty(relay = relay, routeOnly = true)
    internal val bob = TestParty(relay = relay, routeOnly = true)
    internal val aliceContact = UUID.randomUUID().toString()
    internal val bobContact = UUID.randomUUID().toString()
    internal lateinit var relationship: RelationshipId

    @Before
    fun establishTrust() {
        val start = alice.start(PairingMode.IdentityOnly)
        val bobPaired = bob.approve(bob.import(alice.export(start)), alice)
        alice.approve(alice.import(bob.export(bobPaired)), bob)
        relationship = bobPaired.relationshipId!!
        publish(alice, aliceContact, bob)
        publish(bob, bobContact, alice)
    }

    @After fun tearDown() { alice.close(); bob.close() }

    private fun publish(party: TestParty, id: String, peer: TestParty) = party.chatStore.inTransaction {
        party.chatStore.installationDao().insertContact(
            ContactEntity(
                id = id, identityId = peer.identity, activeIdentityId = peer.identity,
                relationshipId = relationship.toHex(), conversationId = "00000000-0000-0000-0000-${id.takeLast(12)}",
                peerName = null, sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified,
                blocked = false, muted = false, pairingState = PairingState.Paired, createdAtMs = 1,
                updatedAtMs = 1, retiredAtMs = null,
            ),
        )
        party.chatStore.installationDao().insertConversation(
            ConversationEntity(
                "00000000-0000-0000-0000-${id.takeLast(12)}", id, null, null, 0, false, null, 1,
            ),
        )
        party.chatStore.transportDao().insertServer(
            ServerEntity(
                origin = TEST_ORIGIN, enrollmentMode = ServerEnrollmentMode.Public,
                enrollmentState = ServerState.Active, credentialRef = "ref", nodeEndpoint = null,
                defaultEndpoint = null, activeKey = TEST_ORIGIN, createdAtMs = 1, updatedAtMs = 1,
                retiredAtMs = null,
            ),
        )
    }

    internal fun contactOf(party: TestParty) = if (party === alice) aliceContact else bobContact
    internal fun peerOf(party: TestParty) = if (party === alice) bob else alice
    internal fun contact(party: TestParty) = party.chatStore.installationDao().contact(contactOf(party))!!
    internal fun change(party: TestParty, edit: (ContactEntity) -> ContactEntity) =
        party.chatStore.installationDao().updateContact(edit(contact(party)))

    internal fun route(party: TestParty) = party.chatStore.transportDao().activeRoute(contactOf(party))

    internal fun offer(party: TestParty = alice): PairingSession {
        val start = party.coordinator.startPairing(PairingMode.RouteOnly, contactOf(party)).ok()
        return runBlocking { party.coordinator.prepareRouteOffer(start.id) }.ok()
    }

    internal fun approveResult(
        party: TestParty, session: PairingSession,
        verification: Verification = Verification.IndependentFingerprint,
    ) = party.coordinator.approvePairing(session.id, session.review!!, verification, peerOf(party).identity, null)

    internal fun approve(party: TestParty, session: PairingSession) = approveResult(party, session).ok()

    internal fun importCode(party: TestParty, text: String) =
        party.coordinator.importPairing(pairingBytes(text), PairingSource.Paste).rejected().code

    /** Bob imports, approves and redeems [offered]. */
    internal fun answer(offered: PairingSession): PairingSession {
        val approved = approve(bob, bob.import(alice.export(offered)))
        return bob.routeResult(approved).ok()
    }

    internal fun finish(answered: PairingSession): PairingSession {
        val approved = approve(alice, alice.import(bob.export(answered)))
        return alice.routeResult(approved).ok()
    }

    internal fun repair() {
        assertEquals(Route.Active, finish(answer(offer())).route)
    }

    internal fun cleanUp(party: TestParty, session: PairingSession) =
        runBlocking { party.coordinator.retryCleanup(session.id) }

    /** Past every code and artifact lifetime, including the skew allowance. */
    internal fun passExpiry(party: TestParty) { party.clock.nowMillis += 800_000 }

    internal fun assertTrustUntouched() {
        for (party in listOf(alice, bob)) {
            val only = party.e2ee.relationships().single()
            assertEquals(relationship, only.relationshipId)
            assertEquals(RelationshipState.ACTIVE, only.state)
        }
    }

    /** A route row for [party]'s contact on a pair the relay may still link. */
    internal fun oldRoute(
        party: TestParty, remote: UUID, status: RouteState = RouteState.Active, active: Boolean = true,
        linked: Boolean = true,
    ): RouteEntity {
        val local = party.transport!!.endpoint
        val link = RouteLink(UUID.randomUUID(), local, remote, true)
        if (linked) relay.links += link
        val row = RouteEntity(
            id = UUID.randomUUID().toString(), linkId = link.id.toString(), contactId = contactOf(party),
            serverId = party.chatStore.transportDao().activeServer()!!.id, localEndpoint = local.toString(),
            remoteEndpoint = remote.toString(), status = status, generation = 0,
            activeKey = contactOf(party).takeIf { active }, createdAtMs = 1, updatedAtMs = 1,
            retiredAtMs = 2L.takeUnless { active },
        )
        party.chatStore.transportDao().insertRoute(row)
        return row
    }

    internal fun linked(row: RouteEntity) = relay.links.any { it.id.toString() == row.linkId }

    internal fun engine(party: TestParty) = LifecycleEngine(
        RoomLifecycleStore(party.chatStore),
        E2eeTrustRevoker(party.e2ee),
        PairingRouteSessions { party.coordinator },
        { party.transport },
        { _, _ -> false },
        { _, _, _ -> Admission.Accepted(Unit) },
        { party.clock.nowMillis },
    )

    internal fun acceptor(party: TestParty) =
        InboundAcceptor(party.chatStore, party.e2ee, party.transport!!.endpoint) { party.clock.nowMillis }

    internal fun sealedText(from: TestParty, text: String): ByteArray {
        val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(1_000), ChatContent.Text(text, null))
        val bytes = (createChatCodec().encode(event, CodecLimits(131_072, 4)) as CodecResult.Value).value
        return from.e2ee.seal(relationship, bytes).envelopeBytes()
    }

    internal fun deliver(envelope: ByteArray, from: UUID, to: TestParty, at: UUID = to.transport!!.endpoint):
        InboundDisposition = acceptor(to).accept(envelope, PacketRoute(from, at))

    internal fun history(party: TestParty) =
        party.chatStore.messageDao().history(contact(party).conversationId)

    internal fun assertCode(expected: ErrorCode, result: PairingResult) =
        assertEquals(expected, result.rejected().code)
}
