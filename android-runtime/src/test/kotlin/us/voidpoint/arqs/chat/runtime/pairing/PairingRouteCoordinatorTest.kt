package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.UUID

/** Exact link binding (plan step 7). */
class PairingRouteCoordinatorTest {
    private val relay = FakeRelay()
    private val issuer = relay.Client()
    private val redeemer = relay.Client()
    private val routes = PairingRouteCoordinator(redeemer, redeemer.endpoint, TEST_ORIGIN)

    private fun code(): String = runBlocking {
        (PairingRouteCoordinator(issuer, issuer.endpoint, TEST_ORIGIN).requestOffer() as TransportResult.Ok).value.code
    }

    private fun link(from: UUID, to: UUID, bidirectional: Boolean = true) =
        RouteLink(UUID.randomUUID(), from, to, bidirectional).also { relay.links += it }

    @Test
    fun onlyTheExactBidirectionalPairAndIdVerify() = runBlocking {
        val other = UUID.randomUUID()
        link(redeemer.endpoint, other)
        link(other, issuer.endpoint)
        link(issuer.endpoint, redeemer.endpoint, bidirectional = false)
        assertEquals(RouteCheck.NotLinked, routes.verify(issuer.endpoint))

        val exact = link(issuer.endpoint, redeemer.endpoint)
        assertEquals(RouteCheck.Verified(exact, false), routes.verify(issuer.endpoint))
        assertEquals(RouteCheck.NotLinked, routes.verify(issuer.endpoint, UUID.randomUUID()))

        link(redeemer.endpoint, issuer.endpoint)
        assertEquals(RouteCheck.Ambiguous, routes.verify(issuer.endpoint))
        assertEquals(RouteCheck.Verified(exact, false), routes.verify(issuer.endpoint, exact.id))
        assertEquals(RouteCheck.Failed(TransportFailure.Invalid), routes.verify(redeemer.endpoint))
    }

    @Test
    fun redemptionCreatesVerifiesAndIsNotRepeated() = runBlocking {
        val code = code()
        val first = routes.redeem(code, issuer.endpoint) as RouteCheck.Verified
        assertTrue(first.redeemed)
        val second = routes.redeem(code, issuer.endpoint) as RouteCheck.Verified
        assertFalse(second.redeemed)
        assertEquals(first.link, second.link)
        assertEquals(1, redeemer.redeemCalls)
    }

    @Test
    fun lostRedemptionResponseIsResolvedByListing() = runBlocking {
        redeemer.redeemFailure = TransportFailure.Uncertain
        redeemer.redeemCommits = true
        assertTrue(routes.redeem(code(), issuer.endpoint) is RouteCheck.Verified)
        assertEquals(1, redeemer.redeemCalls)
    }

    @Test
    fun failuresStayPendingWithoutASecondRedemption() = runBlocking {
        redeemer.redeemFailure = TransportFailure.Uncertain
        assertEquals(RouteCheck.Failed(TransportFailure.Uncertain), routes.redeem(code(), issuer.endpoint))
        assertEquals(1, redeemer.redeemCalls)

        redeemer.redeemFailure = null
        assertEquals(RouteCheck.Failed(TransportFailure.NotFound), routes.redeem("UNKNOWN", issuer.endpoint))
        val late = code()
        relay.expireCodes()
        assertEquals(RouteCheck.Failed(TransportFailure.Conflict), routes.redeem(late, issuer.endpoint))

        redeemer.listFailure = TransportFailure.Temporary
        assertEquals(RouteCheck.Failed(TransportFailure.Temporary), routes.redeem(code(), issuer.endpoint))
        assertEquals("listing must precede redemption", 3, redeemer.redeemCalls)
    }

    @Test
    fun wrongEndpointResultIsReportedForCleanup() = runBlocking {
        val stray = RouteLink(UUID.randomUUID(), UUID.randomUUID(), redeemer.endpoint, true)
        redeemer.redeemOverride = stray
        assertEquals(RouteCheck.Mismatched(stray.id), routes.redeem(code(), issuer.endpoint))
        assertTrue(routes.revoke(stray.id))
        assertTrue("already gone counts as revoked", routes.revoke(stray.id))
        redeemer.revokeFailure = TransportFailure.Temporary
        assertFalse(routes.revoke(stray.id))
    }
}
