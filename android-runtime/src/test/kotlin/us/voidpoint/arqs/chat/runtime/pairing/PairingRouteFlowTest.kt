package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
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
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import java.util.UUID

/** Combined orchestration and generation-bound promotion (plan steps 8 and 9). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingRouteFlowTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    private data class Pair2(val bob: PairingSession, val alice: PairingSession)

    /** Both sides approve; no route work has run yet. */
    private fun approveBoth(): Pair2 {
        val start = alice.startRouted()
        val bobPaired = bob.approve(bob.import(alice.export(start)), alice)
        val alicePaired = alice.approve(alice.import(bob.export(bobPaired)), bob)
        return Pair2(bobPaired, alicePaired)
    }

    private fun publishContact(party: TestParty, peer: TestParty, session: PairingSession, updatedAt: Long = 1) {
        party.chatStore.installationDao().insertContact(ContactEntity(
            id = "contact", identityId = peer.identity, activeIdentityId = peer.identity,
            relationshipId = session.relationshipId!!.toHex(), conversationId = "conversation", peerName = null,
            sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified, blocked = false,
            muted = false, pairingState = PairingState.Paired, createdAtMs = 1, updatedAtMs = updatedAt,
            retiredAtMs = null,
        ))
        party.chatStore.transportDao().insertServer(ServerEntity(
            origin = TEST_ORIGIN, enrollmentMode = ServerEnrollmentMode.Public, enrollmentState = ServerState.Active,
            credentialRef = "ref", nodeEndpoint = null, defaultEndpoint = null, activeKey = TEST_ORIGIN,
            createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
        ))
    }

    private fun activeRoute(party: TestParty) = party.chatStore.transportDao().activeRoute("contact")

    @Test
    fun combinedPairingEstablishesOneExactLinkForBothParties() {
        val (bobPaired, alicePaired) = approveBoth()
        assertEquals(0, bob.transport!!.redeemCalls)

        assertEquals("initiator cannot verify before redemption", Route.Pending, alice.routeResult(alicePaired).ok().route)
        val bobRouted = bob.routeResult(bobPaired).ok()
        val aliceRouted = alice.routeResult(alicePaired).ok()

        val link = relay.links.single()
        for (session in listOf(bobRouted, aliceRouted)) {
            assertEquals(Route.Active, session.route)
            assertEquals(link.id.toString(), session.linkId)
            assertTrue(session.linkOwned)
        }
        assertEquals(1, bob.transport.redeemCalls)
        assertEquals(0, alice.transport!!.redeemCalls)
        assertTrue(bob.routeResult(bobRouted) is PairingResult.Rejected)
    }

    @Test
    fun exportRequiresAnUnexpiredOffer() {
        val start = alice.start(PairingMode.Combined)
        val early = alice.coordinator.exportPairing(start.id) as Admission.Rejected
        assertEquals(ErrorCode.RouteUnavailable, early.error.code)

        alice.transport!!.requestFailure = TransportFailure.Temporary
        assertEquals(ErrorCode.Temporary, runBlocking { alice.coordinator.prepareRouteOffer(start.id) }.rejected().code)
        alice.transport.requestFailure = null

        val offered = runBlocking { alice.coordinator.prepareRouteOffer(start.id) }.ok()
        assertEquals(offered.linkOfferCode, runBlocking { alice.coordinator.prepareRouteOffer(start.id) }.ok().linkOfferCode)
        val route = PairingArtifactCodec().decode(pairingText(alice.export(offered))).route!!
        assertEquals(alice.transport.endpoint, route.endpoint)
        assertEquals(TEST_ORIGIN, route.origin)
        assertEquals(offered.linkOfferCode, route.linkCode)

        alice.clock.nowMillis = 4_000_000_001_000L
        assertEquals(ErrorCode.Expired, (alice.coordinator.exportPairing(start.id) as Admission.Rejected).error.code)
    }

    @Test
    fun responseCarriesResponderEndpointAndNoCode() {
        val (bobPaired, _) = approveBoth()
        val route = PairingArtifactCodec().decode(pairingText(bob.export(bobPaired))).route!!
        assertEquals(bob.transport!!.endpoint, route.endpoint)
        assertNull(route.linkCode)
    }

    @Test
    fun nothingIsRedeemedBeforeApprovalOrForAForeignOrigin() {
        val imported = bob.import(alice.export(alice.startRouted()))
        assertTrue(bob.routeResult(imported) is PairingResult.Rejected)
        TestParty(origin = "https://other.example", relay = relay).use { carol ->
            val result = carol.coordinator.importPairing(alice.export(alice.startRouted()), PairingSource.Paste)
            assertEquals(ErrorCode.WrongOrigin, result.rejected().code)
        }
        assertEquals(0, bob.transport!!.redeemCalls)
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun lostRedemptionResponseRecoversAcrossRestartWithoutRedeemingAgain() {
        val (bobPaired, _) = approveBoth()
        bob.transport!!.redeemFailure = TransportFailure.Uncertain
        bob.transport.redeemCommits = true
        // The response is lost and the follow-up listing also fails.
        bob.transport.onRedeem = { bob.transport.listFailure = TransportFailure.Temporary }
        assertEquals(ErrorCode.Temporary, bob.routeResult(bobPaired).rejected().code)
        assertTrue(bob.session(bobPaired).redeemAttempted)

        bob.transport.onRedeem = {}
        bob.transport.listFailure = null
        bob.restart()
        val routed = bob.routeResult(bobPaired).ok()
        assertEquals(Route.Active, routed.route)
        assertTrue(routed.linkOwned)
        assertEquals(1, bob.transport.redeemCalls)
    }

    @Test
    fun consumedCodeKeepsTrustAndLeavesRoutePending() {
        val (bobPaired, _) = approveBoth()
        bob.transport!!.redeemFailure = TransportFailure.Conflict
        assertEquals(ErrorCode.RouteUnavailable, bob.routeResult(bobPaired).rejected().code)
        assertTrue(bob.session(bobPaired).needsRoute())
        assertEquals(1, bob.e2ee.relationships().size)
    }

    @Test
    fun mismatchedRedemptionIsRevokedAndNeverPromoted() {
        val (bobPaired, _) = approveBoth()
        bob.transport!!.redeemOverride = RouteLink(UUID.randomUUID(), UUID.randomUUID(), bob.transport.endpoint, true)
        bob.transport.revokeFailure = TransportFailure.Temporary
        assertEquals(ErrorCode.PairingMismatch, bob.routeResult(bobPaired).rejected().code)
        assertEquals(1, bob.session(bobPaired).strayLinkIds.size)
        assertEquals(Route.Pending, bob.session(bobPaired).route)

        bob.transport.revokeFailure = null
        bob.restart()
        assertTrue(runBlocking { bob.coordinator.retryCleanup(bobPaired.id) }.ok().strayLinkIds.isEmpty())
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun publishedContactGetsAGenerationBoundRouteRow() {
        val (bobPaired, _) = approveBoth()
        publishContact(bob, alice, bobPaired)
        bob.routeResult(bobPaired).ok()
        val row = activeRoute(bob)!!
        assertEquals(relay.links.single().id.toString(), row.linkId)
        assertEquals(alice.transport!!.endpoint.toString(), row.remoteEndpoint)
        assertEquals(0L, row.generation)
    }

    @Test
    fun contactChangedDuringTheNetworkCallRejectsTheStaleResult() {
        val (bobPaired, _) = approveBoth()
        publishContact(bob, alice, bobPaired)
        bob.transport!!.onRedeem = {
            val contact = bob.chatStore.installationDao().contact("contact")!!
            bob.chatStore.installationDao().updateContact(contact.copy(updatedAtMs = 2))
        }
        assertEquals(ErrorCode.RouteUnavailable, bob.routeResult(bobPaired).rejected().code)
        assertNull(activeRoute(bob))
        assertEquals(Route.Pending, bob.session(bobPaired).route)

        // A fresh operation captures the new generation and confirms the existing link.
        bob.transport.onRedeem = {}
        assertEquals(Route.Active, bob.routeResult(bobPaired).ok().route)
        assertNotNull(activeRoute(bob))
        assertEquals(1, bob.transport.redeemCalls)
    }

    @Test
    fun abandonBlockOrRevocationDuringTheNetworkCallPreventsPromotion() {
        for (change in listOf("abandon", "block", "revoke")) {
            val carol = TestParty(relay = relay)
            try {
                val start = alice.startRouted()
                val paired = carol.approve(carol.import(alice.export(start)), alice)
                if (change == "block") publishContact(carol, alice, paired)
                carol.transport!!.onRedeem = {
                    when (change) {
                        "abandon" -> carol.coordinator.keepIdentityOnly(paired.id)
                        "revoke" -> carol.e2ee.revokeRelationship(paired.relationshipId!!)
                        else -> {
                            val contact = carol.chatStore.installationDao().contact("contact")!!
                            carol.chatStore.installationDao().updateContact(contact.copy(blocked = true))
                        }
                    }
                }
                val result = carol.routeResult(paired)
                assertEquals(change, ErrorCode.RouteUnavailable, result.rejected().code)
                assertFalse(change, carol.session(paired).route == Route.Active)
            } finally {
                carol.close()
            }
        }
    }

    @Test
    fun aLinkAlreadyRecordedForAnotherContactIsNotRecordedAgain() {
        val (bobPaired, _) = approveBoth()
        publishContact(bob, alice, bobPaired)
        val link = RouteLink(UUID.randomUUID(), alice.transport!!.endpoint, bob.transport!!.endpoint, true)
        relay.links += link
        bob.chatStore.transportDao().insertRoute(us.voidpoint.arqs.chat.runtime.storage.RouteEntity(
            id = "other-row", linkId = link.id.toString(), contactId = "someone-else",
            serverId = bob.chatStore.transportDao().activeServer()!!.id, localEndpoint = "a", remoteEndpoint = "b",
            status = us.voidpoint.arqs.chat.runtime.storage.RouteState.Active, generation = 0,
            activeKey = "someone-else", createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
        ))
        assertEquals(ErrorCode.PairingMismatch, bob.routeResult(bobPaired).rejected().code)
        assertNull(activeRoute(bob))
        assertEquals(Route.Pending, bob.session(bobPaired).route)
    }
}
