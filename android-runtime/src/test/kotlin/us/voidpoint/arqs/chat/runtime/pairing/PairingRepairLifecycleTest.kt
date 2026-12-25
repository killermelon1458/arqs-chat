package us.voidpoint.arqs.chat.runtime.pairing

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity

/** Repair windows, and block, disconnect and remove around a repair and its unanswered offers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingRepairLifecycleTest : RepairFixture() {
    private val rejected = InboundDisposition.Release(AckReason.Rejected)
    private val retained = InboundDisposition.Retain(RetainReason.RouteUnavailable)

    private fun windows(party: TestParty) =
        RoomLifecycleStore(party.chatStore).jobs().filter { it.kind == CleanupKind.RepairWindow }

    /** The peer redeems an offer it was shown, without going through pairing. */
    private fun redeemLate(session: PairingSession): RouteLink {
        val before = relay.links.toSet()
        runBlocking { bob.transport!!.redeemLink(session.linkOfferCode!!, bob.transport.endpoint) }
        return (relay.links - before).single()
    }

    @Test
    fun earlyResponderTrafficWaitsForTheImportAndIsThenAccepted() {
        // Alice still routes to an endpoint Bob has left.
        oldRoute(alice, UUID.randomUUID())
        val envelope = sealedText(bob, "early")
        val from = bob.transport!!.endpoint
        assertEquals("no window yet", rejected, deliver(envelope, from, alice))

        val offered = offer()
        val answered = answer(offered)
        assertEquals(retained, deliver(envelope, from, alice))
        assertEquals("another destination", rejected, deliver(envelope, from, alice, at = UUID.randomUUID()))
        finish(answered)
        assertTrue("promotion closes the window", windows(alice).isEmpty())
        assertEquals(InboundDisposition.Release(AckReason.Committed), deliver(envelope, from, alice))
        assertEquals("early", history(alice).single().content)
    }

    @Test
    fun aDisconnectEndsTheWindowAndTheRepair() {
        oldRoute(alice, UUID.randomUUID())
        val answered = answer(offer())
        val from = bob.transport!!.endpoint
        engine(alice).disconnect(aliceContact)
        assertTrue(windows(alice).isEmpty())
        assertEquals(rejected, deliver(sealedText(bob, "late"), from, alice))
        assertTrue(alice.coordinator.importPairing(bob.export(answered), us.voidpoint.arqs.chat.contract.PairingSource.Paste)
            is PairingResult.Rejected)
        // An offer made afterwards opens a new window.
        offer()
        assertEquals(retained, deliver(sealedText(bob, "again"), from, alice))
    }

    @Test
    fun theWindowEndsAtItsDeadlineAndAClockSetBackDoesNotExtendIt() {
        oldRoute(alice, UUID.randomUUID())
        offer()
        val week = 7L * 24 * 3600 * 1000
        val engine = engine(alice)
        assertEquals("not counted as cleanup", 0, runBlocking { engine.runCleanup() })
        assertTrue(engine.pendingCleanup(aliceContact).isEmpty())
        runBlocking { engine.retryCleanup(aliceContact) }
        assertEquals("a retry keeps the window", 1, windows(alice).size)

        alice.clock.nowMillis -= 30 * week
        runBlocking { engine.runCleanup() }
        assertEquals(alice.clock.nowMillis + week, windows(alice).single().nextAttemptAtMs)

        alice.restart()
        alice.clock.nowMillis += week - 1
        runBlocking { engine(alice).runCleanup() }
        assertEquals(1, windows(alice).size)
        alice.clock.nowMillis += 1
        assertEquals(rejected, deliver(sealedText(bob, "expired"), bob.transport!!.endpoint, alice))
        runBlocking { engine(alice).runCleanup() }
        assertTrue(windows(alice).isEmpty())
    }

    @Test
    fun aBlockRevokesAllLinksDuringAnAnsweredRepairAndRetriesOffline() {
        val other = RouteLink(UUID.randomUUID(), bob.transport!!.endpoint, UUID.randomUUID(), true)
        relay.links += other
        val replaced = oldRoute(bob, UUID.randomUUID(), active = false)
        val answered = answer(offer())
        assertEquals(3, relay.links.size)
        val engine = engine(bob)
        engine.setBlocked(bobContact, true)
        bob.transport.revokeFailure = TransportFailure.Temporary
        assertTrue(runBlocking { engine.runCleanup() } > 0)
        bob.transport.revokeFailure = null
        bob.clock.nowMillis += 800_000
        assertEquals(0, runBlocking { engine.runCleanup() })
        assertEquals(listOf(other), relay.links)
        assertFalse(linked(replaced))
        assertNull(route(bob))
        assertTrue(bob.routeResult(answered) is PairingResult.Rejected)
    }

    @Test
    fun aRemovalRevokesAllLinksAfterRedemption() {
        answer(offer())
        val engine = engine(bob)
        engine.remove(bobContact, false)
        assertEquals(0, runBlocking { engine.runCleanup() })
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun aDisconnectRevokesAllLinksAfterRedemption() {
        val replaced = oldRoute(bob, UUID.randomUUID(), active = false)
        answer(offer())
        val engine = engine(bob)
        engine.disconnect(bobContact)
        assertEquals(0, runBlocking { engine.runCleanup() })
        assertTrue(relay.links.isEmpty())
        assertFalse(linked(replaced))
    }

    @Test
    fun aLateRedemptionOfAnUnansweredOfferIsFoundByTheLaterListing() {
        // Codes are issued on the same clock the offerer reads.
        relay.codeExpiresAt = { alice.clock.nowMillis / 1000 + 600 }
        for (blocked in listOf(false, true)) {
            val offered = offer()
            if (blocked) engine(alice).setBlocked(aliceContact, true)
            else alice.coordinator.cancelPairing(offered.id).ok()
            assertEquals(PairingStage.Cancelled, alice.session(offered).stage)
            assertEquals(
                "an empty listing does not finish it", ErrorCode.CleanupPending,
                cleanUp(alice, offered).rejected().code,
            )
            val late = redeemLate(offered)
            alice.transport!!.revokeFailure = TransportFailure.Temporary
            assertTrue(cleanUp(alice, offered) is PairingResult.Rejected)
            alice.transport.revokeFailure = null
            assertTrue("still before expiry", cleanUp(alice, offered) is PairingResult.Rejected)
            assertFalse("revoked at once", late in relay.links)

            // At expiry plus skew the code may still be redeemable.
            alice.clock.nowMillis = (alice.session(offered).linkOfferExpiresAt!! + 120) * 1000
            assertTrue(cleanUp(alice, offered) is PairingResult.Rejected)
            alice.clock.nowMillis += 1000
            cleanUp(alice, offered).ok()
        }
    }

    @Test
    fun aSupersededOfferLeavesItsLinkUntilADisconnect() {
        val first = offer()
        val second = offer()
        alice.coordinator.cancelPairing(second.id).ok()
        val late = redeemLate(first)
        passExpiry(alice)
        cleanUp(alice, first).ok()
        assertTrue(late in relay.links)
        assertEquals(setOf(late.id.toString()), alice.session(first).retainedLinkIds)

        val engine = engine(alice)
        engine.disconnect(aliceContact)
        assertEquals(0, runBlocking { engine.runCleanup() })
        assertFalse(late in relay.links)
        assertTrue(alice.coordinator.recoverPending().retainedLinkIds.isEmpty())
    }

    @Test
    fun anUnimportedExpiredOfferLeavesItsLinkForTheNextRepairAndABlockRevokesIt() {
        val older = offer()
        answer(older)
        val link = relay.links.single()
        passExpiry(alice)
        alice.coordinator.recoverPending()
        assertEquals(PairingStage.Expired, alice.session(older).stage)
        cleanUp(alice, older).ok()
        assertEquals(link, relay.links.single())

        val engine = engine(alice)
        engine.setBlocked(aliceContact, true)
        assertEquals(0, runBlocking { engine.runCleanup() })
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun anUnreadableRowDoesNotCancelRepairsStartedAfterADisconnect() {
        val before = offer()
        alice.chatStore.pairingSessionDao().saveSession(
            PairingSessionEntity(UUID.randomUUID().toString(), ByteArray(40)),
        )
        val engine = engine(alice)
        engine.disconnect(aliceContact)
        assertEquals(PairingStage.Cancelled, alice.session(before).stage)
        alice.clock.nowMillis += 1_000
        val after = offer()
        assertTrue(runBlocking { engine.runCleanup() } > 0)
        engine.recover()
        assertEquals(PairingStage.Invitation, alice.session(after).stage)

        // A second disconnect covers it.
        alice.clock.nowMillis += 1_000
        engine.disconnect(aliceContact)
        assertEquals(PairingStage.Cancelled, alice.session(after).stage)
    }

    @Test
    fun aServerSwitchOrNewEndpointEndsPendingCleanupOnceTheCodeHasExpired() {
        for (switched in listOf(false, true)) {
            alice.clock.nowMillis = System.currentTimeMillis()
            relay.links.clear()
            val invited = alice.startRouted(PairingMode.Combined)
            alice.coordinator.cancelPairing(invited.id).ok()
            val late = redeemLate(invited)
            val routed = alice.coordinator
            val replacement = relay.Client()
            alice.coordinator = if (switched) {
                engine(alice).switchServer("https://other.example")
                PairingCoordinator(
                    alice.chatStore, alice.e2ee, alice.protector, alice.clock, "https://other.example",
                )
            } else {
                PairingCoordinator(
                    alice.chatStore, alice.e2ee, alice.protector, alice.clock, TEST_ORIGIN,
                    PairingRouteCoordinator(replacement, replacement.endpoint, TEST_ORIGIN),
                )
            }
            assertEquals(
                "still redeemable", ErrorCode.CleanupPending, cleanUp(alice, invited).rejected().code,
            )
            passExpiry(alice)
            cleanUp(alice, invited).ok()
            assertTrue(invited.id in alice.coordinator.recoverPending().linkMayRemain)
            assertTrue("no other credential touches it", late in relay.links)
            assertEquals(0, replacement.revokeCalls)
            if (switched) {
                assertEquals(0, runBlocking { engine(alice).runCleanup() })
            }
            alice.coordinator = routed
        }
    }

    @Test
    fun aLinkAnotherOutstandingOfferCouldHaveMadeIsLeftAndDisclosed() {
        // A second offer whose baseline predates the link: a combined invitation.
        val first = offer()
        val second = alice.startRouted()
        alice.coordinator.cancelPairing(first.id).ok()
        val late = redeemLate(first)
        passExpiry(alice)
        alice.coordinator.cancelPairing(second.id).ok()
        cleanUp(alice, first).ok()
        assertTrue("not wrongly revoked", late in relay.links)
        assertEquals(setOf(late.id.toString()), alice.session(first).retainedLinkIds)
        assertTrue(late.id.toString() in alice.coordinator.recoverPending().retainedLinkIds)
        // Once the first is finished, the other offer's own cleanup releases the link.
        cleanUp(alice, second).ok()
        assertFalse(late in relay.links)
    }

    @Test
    fun anOrphanIsNotTakenFromAnotherContactsRouteAndUnreadableRowsKeepCleanupPending() {
        val offered = offer()
        val elsewhere = RouteLink(UUID.randomUUID(), alice.transport!!.endpoint, UUID.randomUUID(), true)
        relay.links += elsewhere
        alice.chatStore.transportDao().insertRoute(
            us.voidpoint.arqs.chat.runtime.storage.RouteEntity(
                id = "other", linkId = elsewhere.id.toString(), contactId = "someone-else",
                serverId = alice.chatStore.transportDao().activeServer()!!.id,
                localEndpoint = elsewhere.from.toString(), remoteEndpoint = elsewhere.to.toString(),
                status = us.voidpoint.arqs.chat.runtime.storage.RouteState.Active, generation = 0,
                activeKey = "someone-else", createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
            ),
        )
        alice.coordinator.cancelPairing(offered.id).ok()
        val late = redeemLate(offered)
        passExpiry(alice)

        val rowId = UUID.randomUUID().toString()
        alice.chatStore.pairingSessionDao().saveSession(PairingSessionEntity(rowId, ByteArray(40)))
        assertTrue(cleanUp(alice, offered) is PairingResult.Rejected)
        assertTrue("unattributable while a row is unreadable", late in relay.links)

        alice.coordinator.quarantineSession(rowId)
        cleanUp(alice, offered).ok()
        assertTrue("a set-aside row may own it", late in relay.links)
        assertEquals(setOf(late.id.toString()), alice.session(offered).retainedLinkIds)
        assertTrue(elsewhere in relay.links)
    }

    @Test
    fun anUnansweredCombinedInvitationIsAlsoCleanedUpLate() {
        val invited = alice.startRouted(PairingMode.Combined)
        alice.coordinator.cancelPairing(invited.id).ok()
        val late = redeemLate(invited)
        passExpiry(alice)
        cleanUp(alice, invited).ok()
        assertFalse(late in relay.links)
    }

    @Test
    fun serverSwitchAbandonsRepairs() {
        val offered = offer()
        engine(alice).switchServer("https://other.example")
        assertEquals(PairingStage.Cancelled, alice.session(offered).stage)
        assertTrue(windows(alice).isEmpty())
    }
}
