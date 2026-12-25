package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.e2ee.store.InvitationState
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.util.UUID

/** Local-first cancellation and ownership-bounded cleanup (plan step 11). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingCleanupTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    private fun states(party: TestParty) = party.e2ee.relationships().map { it.state }

    private fun unrelatedLink(): RouteLink =
        RouteLink(UUID.randomUUID(), bob.transport!!.endpoint, UUID.randomUUID(), true).also { relay.links += it }

    private fun cleanup(party: TestParty, session: PairingSession) =
        runBlocking { party.coordinator.retryCleanup(session.id) }

    private fun paired(): Pair<PairingSession, PairingSession> {
        val bobPaired = bob.approve(bob.import(alice.export(alice.startRouted())), alice)
        return bobPaired to alice.approve(alice.import(bob.export(bobPaired)), bob)
    }

    @Test
    fun cancellingAnInvitationInvalidatesItAndBlocksTheResponse() {
        val start = alice.startRouted()
        val response = bob.export(bob.approve(bob.import(alice.export(start)), alice))
        alice.coordinator.cancelPairing(start.id).ok()
        assertEquals(InvitationState.CANCELLED, alice.e2ee.listInvitations().single().state)
        assertEquals(
            ErrorCode.Cancelled,
            alice.coordinator.importPairing(response, us.voidpoint.arqs.chat.contract.PairingSource.Paste)
                .rejected().code,
        )
        assertEquals(PairingStage.Cancelled, alice.coordinator.cancelPairing(start.id).ok().stage)
    }

    @Test
    fun declineCreatesNothingAndCompletedPairingsCannotBeDeclined() {
        val review = bob.import(alice.export(alice.startRouted()))
        assertEquals(Route.Missing, bob.coordinator.declinePairing(review.id).ok().route)
        assertTrue(bob.e2ee.relationships().isEmpty())
        assertEquals(0, bob.transport!!.redeemCalls)

        val (bobPaired, _) = paired()
        assertTrue(bob.coordinator.declinePairing(bobPaired.id) is PairingResult.Rejected)
        assertTrue(bob.coordinator.cancelPairing(bobPaired.id) is PairingResult.Rejected)
        bob.routeResult(bobPaired).ok()
        assertTrue("established route", bob.coordinator.discardPending(bobPaired.id) is PairingResult.Rejected)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
    }

    @Test
    fun discardIsRecordedBeforeTrustIsReleased() {
        val (bobPaired, _) = paired()
        bob.protector.wrapFailure = false
        assertTrue(bob.coordinator.discardPending(bobPaired.id) is PairingResult.Rejected)
        assertEquals("nothing is revoked without a record", listOf(RelationshipState.ACTIVE), states(bob))

        bob.protector.wrapsBeforeFailure = 1
        assertEquals(ErrorCode.CleanupPending, bob.coordinator.discardPending(bobPaired.id).rejected().code)
        bob.protector.wrapFailure = null
        bob.restart()
        assertEquals(listOf(bobPaired.id), bob.coordinator.recoverPending().cleanupPending.map { it.id })
        assertNull(cleanup(bob, bobPaired).ok().relationshipId)
        assertEquals(listOf(RelationshipState.REVOKED), states(bob))
    }

    @Test
    fun discardAfterUncertainRedemptionRevokesOnlyTheNewLink() {
        val keep = unrelatedLink()
        val (bobPaired, _) = paired()
        bob.transport!!.redeemFailure = TransportFailure.Uncertain
        bob.transport.redeemCommits = true
        bob.transport.onRedeem = { bob.transport.listFailure = TransportFailure.Temporary }
        bob.routeResult(bobPaired)
        bob.transport.onRedeem = {}

        // The route attempt published the contact, so only the route can be given up.
        assertTrue(bob.coordinator.discardPending(bobPaired.id) is PairingResult.Rejected)
        val discarded = bob.coordinator.keepIdentityOnly(bobPaired.id).ok()
        assertEquals(Route.CleanupPending, discarded.route)
        assertEquals(ErrorCode.CleanupPending, cleanup(bob, bobPaired).rejected().code)
        assertEquals(2, relay.links.size)

        bob.transport.listFailure = null
        bob.restart()
        assertEquals(Route.Missing, cleanup(bob, bobPaired).ok().route)
        assertEquals(listOf(keep), relay.links)
        assertEquals("no repeated redemption", 1, bob.transport.redeemCalls)
    }

    @Test
    fun linkThatPredatesTheOfferIsPreserved() {
        val existing = RouteLink(UUID.randomUUID(), alice.transport!!.endpoint, bob.transport!!.endpoint, true)
        relay.links += existing
        val (_, alicePaired) = paired()
        alice.coordinator.discardPending(alicePaired.id).ok()
        // The offer's code cannot be cancelled, so cleanup finishes only after it expires.
        alice.clock.nowMillis += 800_000
        cleanup(alice, alicePaired).ok()
        assertEquals(listOf(existing), relay.links)
        assertEquals(0, alice.transport.revokeCalls)
    }

    @Test
    fun failedRevocationStaysPendingAndKeepingIdentityPreservesTrust() {
        val (bobPaired, alicePaired) = paired()
        bob.routeResult(bobPaired).ok()
        assertEquals(1, relay.links.size)

        // Alice never verified; giving up the route removes the link her offer produced.
        alice.transport!!.revokeFailure = TransportFailure.Temporary
        alice.coordinator.keepIdentityOnly(alicePaired.id).ok()
        assertEquals(ErrorCode.CleanupPending, cleanup(alice, alicePaired).rejected().code)
        alice.transport.revokeFailure = null
        alice.clock.nowMillis += 800_000
        cleanup(alice, alicePaired).ok()
        assertTrue(relay.links.isEmpty())
        assertEquals(listOf(RelationshipState.ACTIVE), states(alice))
    }

    @Test
    fun cancellationDuringRedemptionCleansUpTheLateLink() {
        val (bobPaired, _) = paired()
        bob.transport!!.onRedeem = {
            assertTrue(bob.coordinator.discardPending(bobPaired.id) is PairingResult.Rejected)
            bob.coordinator.keepIdentityOnly(bobPaired.id).ok()
        }
        assertEquals(ErrorCode.RouteUnavailable, bob.routeResult(bobPaired).rejected().code)
        assertTrue(relay.links.isEmpty())
        val stored = bob.session(bobPaired)
        assertTrue(stored.routeAbandoned)
        assertEquals(false, stored.needsCleanup())
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
    }
}
