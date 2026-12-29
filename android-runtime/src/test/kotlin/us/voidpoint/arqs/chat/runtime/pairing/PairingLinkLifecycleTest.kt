package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route

/** Links left by exchanges that end without completing, and the QR size of what is exchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingLinkLifecycleTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    private fun cleanup(session: PairingSession) = runBlocking { alice.coordinator.retryCleanup(session.id) }

    /** Bob approves and redeems; alice imports the response but has not approved it. */
    private fun answered(start: PairingSession): Pair<PairingSession, PairingSession> {
        val accepted = bob.approve(bob.import(alice.export(start)), alice)
        bob.routeResult(accepted).ok()
        return accepted to alice.import(bob.export(accepted))
    }

    @Test
    fun anExpiredInvitationRevokesTheLinkThePeerRedeemed() {
        val (_, response) = answered(alice.startRouted())
        assertEquals(1, relay.links.size)
        // Past the session and the offer's code, including the skew allowance.
        alice.clock.nowMillis += 13 * 60_000

        val recovery = alice.coordinator.recoverPending()
        assertEquals(listOf(response.id), recovery.cleanupPending.map { it.id })
        val expired = alice.session(response)
        assertEquals(PairingStage.Expired, expired.stage)
        assertEquals(Route.CleanupPending, expired.route)
        assertEquals(Route.Missing, cleanup(response).ok().route)
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun aRedemptionAnsweredWithAnotherContactsLinkDoesNotRemoveIt() {
        val carol = TestParty(relay = relay)
        try {
            // Alice has a working link with Carol.
            val first = alice.startRouted()
            val accepted = carol.approve(carol.import(alice.export(first)), alice)
            carol.routeResult(accepted).ok()
            val completed = alice.approve(alice.import(carol.export(accepted)), carol)
            alice.routeResult(completed).ok()
            val carols = relay.links.single()

            // Then the relay answers Alice's redemption of Bob's code with that link.
            val invitation = bob.startRouted()
            val response = alice.approve(alice.import(bob.export(invitation)), bob)
            alice.transport!!.redeemOverride = carols
            alice.routeResult(response).rejected()

            assertEquals(listOf(carols), relay.links)
            cleanup(response)
            assertEquals(listOf(carols), relay.links)
            assertEquals(0, alice.transport.revokeCalls)
        } finally {
            carol.close()
        }
    }

    /** Bob redeems alice's waiting offer; the relay then answers alice's redemption of carol's code with it. */
    private fun answeredWithAWaitingLink(carol: TestParty): Triple<PairingSession, PairingSession, PairingSession> {
        val waiting = alice.startRouted()
        val accepted = bob.approve(bob.import(alice.export(waiting)), alice)
        bob.routeResult(accepted).ok()
        val link = relay.links.single()
        val invitation = carol.startRouted()
        val response = alice.approve(alice.import(carol.export(invitation)), carol)
        alice.transport!!.redeemOverride = link
        return Triple(waiting, accepted, response)
    }

    @Test
    fun aListThatLeavesOutAWaitingPairingsLinkDoesNotRemoveIt() {
        val carol = TestParty(relay = relay)
        try {
            val (waiting, accepted, response) = answeredWithAWaitingLink(carol)
            val theirs = relay.links.single()
            alice.transport!!.omitted = setOf(theirs.id)

            alice.routeResult(response).rejected()
            cleanup(response)

            assertEquals(listOf(theirs), relay.links)
            assertEquals(0, alice.transport.revokeCalls)
            assertEquals("left in place and disclosed", setOf(theirs.id.toString()), alice.session(response).retainedLinkIds)
            // The pairing that was waiting for it still completes.
            alice.transport.omitted = emptySet()
            val completed = alice.approve(alice.import(bob.export(accepted)), bob)
            assertEquals(Route.Active, alice.routeResult(completed).ok().route)
            assertEquals(waiting.id, completed.id)
        } finally {
            carol.close()
        }
    }

    @Test
    fun aListThatShowsAWaitingPairingsLinkDoesNotRemoveIt() {
        val carol = TestParty(relay = relay)
        try {
            val (_, _, response) = answeredWithAWaitingLink(carol)
            val theirs = relay.links.single()
            alice.routeResult(response).rejected()
            cleanup(response)
            assertEquals(listOf(theirs), relay.links)
            assertEquals(0, alice.transport!!.revokeCalls)
        } finally {
            carol.close()
        }
    }

    @Test
    fun aResponseToOneInvitationCannotBeFiledUnderAnother() {
        val mode = us.voidpoint.arqs.chat.contract.PairingMode.IdentityOnly
        val first = alice.start(mode)
        val second = alice.start(mode)
        val reply = bob.export(bob.approve(bob.import(alice.export(second)), alice))
        val exchange = { it: PairingSession -> alice.session(it).exchangeId.toString() }
        val (prefix, body) = pairingText(reply).split(":", limit = 2)
        val json = String(java.util.Base64.getUrlDecoder().decode(body))
        val changed = json.replace(exchange(second), exchange(first))
        org.junit.Assert.assertNotEquals("the test must change the reference", json, changed)
        val relabelled = pairingBytes(
            prefix + ":" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(changed.toByteArray()),
        )

        val result = alice.coordinator.importPairing(relabelled, us.voidpoint.arqs.chat.contract.PairingSource.Paste)

        assertEquals(ErrorCode.PairingMismatch, result.rejected().code)
    }

    @Test
    fun cleanupWaitsWhileAnUnansweredOfferCouldOwnTheLink() {
        val first = alice.startRouted()
        val second = alice.startRouted()
        val (_, response) = answered(first)
        alice.coordinator.cancelPairing(first.id).ok()

        assertEquals(ErrorCode.CleanupPending, cleanup(response).rejected().code)
        assertEquals("the link might belong to the second offer", 1, relay.links.size)

        alice.coordinator.cancelPairing(second.id).ok()
        assertEquals("the code is still redeemable", ErrorCode.CleanupPending, cleanup(response).rejected().code)
        assertTrue("but the link is revoked at once", relay.links.isEmpty())
        alice.clock.nowMillis += 13 * 60_000
        cleanup(response).ok()
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun endedExchangesWithTheSamePeerDoNotStrandEachOthersLink() {
        val (_, response) = answered(alice.startRouted())
        alice.coordinator.cancelPairing(response.id).ok()
        // A second ended session naming the same peer endpoint must not protect the link.
        alice.coordinator.store.save(
            alice.session(response).copy(id = us.voidpoint.arqs.chat.contract.SessionId(java.util.UUID.randomUUID())),
        )
        alice.clock.nowMillis += 13 * 60_000
        cleanup(response).ok()
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun aLateResponseSaysWhyTheInvitationCannotBeAnswered() {
        val start = alice.startRouted()
        val reply = bob.export(bob.approve(bob.import(alice.export(start)), alice))
        alice.clock.nowMillis += 11 * 60_000
        alice.coordinator.recoverPending()
        assertEquals(
            ErrorCode.Expired,
            alice.coordinator.importPairing(reply, us.voidpoint.arqs.chat.contract.PairingSource.Camera).rejected().code,
        )
    }

    @Test
    fun combinedInvitationAndResponseEachFitOneQrCode() {
        val start = alice.startRouted()
        val invitation = alice.export(start)
        val response = bob.export(bob.approve(bob.import(invitation), alice))
        // Version 40 at the lowest correction level holds 2953 bytes.
        println("qr-bytes invitation=${invitation.copyBytes().size} response=${response.copyBytes().size}")
        assertTrue(invitation.copyBytes().size <= 2953)
        assertTrue(response.copyBytes().size <= 2953)
    }
}
