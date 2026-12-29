package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.OpenResult
import java.util.UUID

/** End-to-end qualification over the pinned engine, protected Room rows and a fake relay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingQualificationTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    @Test
    fun combinedPairingSurvivesARestartAtEveryStageAndYieldsAWorkingRelationship() {
        val start = alice.startRouted()
        alice.restart()
        val wrapper = alice.export(alice.session(start))

        val review = bob.import(wrapper, PairingSource.Camera)
        bob.restart()
        val bobPaired = bob.approve(bob.session(review), alice)
        bob.restart()
        val response = bob.export(bob.session(bobPaired))

        val imported = alice.import(response)
        alice.restart()
        val alicePaired = alice.approve(alice.session(imported), bob)
        alice.restart()

        assertEquals(Route.Active, bob.routeResult(bobPaired).ok().route)
        assertEquals(Route.Active, alice.routeResult(alicePaired).ok().route)
        assertEquals(1, relay.links.size)
        assertEquals(bobPaired.relationshipId, alicePaired.relationshipId)

        // The pinned engine authenticates traffic in both directions.
        for ((from, to) in listOf(alice to bob, bob to alice)) {
            val sealed = from.e2ee.seal(alicePaired.relationshipId!!, "hello".toByteArray())
            assertTrue(to.e2ee.open(sealed.envelopeBytes()).status == OpenResult.Status.VERIFIED)
        }
    }

    @Test
    fun protectedRowsHoldNoPlaintextArtifactCodeOrFingerprint() {
        val start = alice.startRouted()
        bob.approve(bob.import(alice.export(start)), alice)
        for (party in listOf(alice, bob)) {
            val rows = party.chatStore.inTransaction { party.chatStore.pairingSessionDao().sessions() }
            for (row in rows) {
                val text = String(row.protectedPayload, Charsets.ISO_8859_1)
                for (secret in listOf("e2ee1:", "arqschat1:", start.linkOfferCode!!, alice.identity, bob.identity)) {
                    assertFalse(secret in text)
                }
            }
        }
    }

    @Test
    fun changedKeysReplaceTheOldRelationshipOnlyWhenNamed() {
        val first = bob.approve(bob.import(alice.export(alice.start(PairingMode.IdentityOnly))), alice)
        val contactId = UUID.randomUUID().toString()
        bob.chatStore.installationDao().insertContact(ContactEntity(
            id = contactId, identityId = alice.identity, activeIdentityId = alice.identity,
            relationshipId = first.relationshipId!!.toHex(), conversationId = "conversation", peerName = null,
            sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified, blocked = false,
            muted = false, pairingState = PairingState.Paired, createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
        ))
        TestParty(relay = relay).use { reinstalled ->
            val start = reinstalled.startRouted()
            val review = bob.import(reinstalled.export(start))
            val paired = bob.approveResult(review, reinstalled, contactId).ok()
            assertTrue(paired.replacing)
            val response = bob.export(paired)
            val done = reinstalled.approve(reinstalled.import(response), bob)
            assertEquals(Route.Active, bob.routeResult(paired).ok().route)
            assertEquals(Route.Active, reinstalled.routeResult(done).ok().route)

            val old = bob.e2ee.relationships().single { it.relationshipId == first.relationshipId }
            assertEquals(us.voidpoint.arqs.e2ee.store.RelationshipState.REVOKED, old.state)
            // Contact publication belongs to application integration; PAIR records what it replaced.
            assertEquals(first.relationshipId!!.toHex(), bob.session(paired).approval!!.replaceRelationshipId)
        }
    }

    @Test
    fun routeRecoveryAfterAStrayLinkAndRestart() {
        val bobPaired = bob.approve(bob.import(alice.export(alice.startRouted())), alice)
        bob.transport!!.redeemOverride = RouteLink(UUID.randomUUID(), UUID.randomUUID(), bob.transport.endpoint, true)
        assertEquals(ErrorCode.PairingMismatch, bob.routeResult(bobPaired).rejected().code)
        bob.transport.redeemOverride = null
        bob.restart()
        assertEquals(listOf(bobPaired.id), bob.coordinator.recoverPending().routePending.map { it.id })
        assertEquals(Route.Active, bob.routeResult(bobPaired).ok().route)
        assertEquals(1, relay.links.size)
    }

    @Test
    fun initiatorWithoutAnOfferNeverClaimsAnExistingLink() {
        // Enrollment happens after the invitation was exported, so no offer or baseline exists.
        TestParty().use { unenrolled ->
            val start = unenrolled.start(PairingMode.Combined)
            val paired = bob.approve(bob.import(unenrolled.export(start)), unenrolled)
            val done = unenrolled.approve(unenrolled.import(bob.export(paired)), bob)
            val existing = RouteLink(UUID.randomUUID(), alice.transport!!.endpoint, bob.transport!!.endpoint, true)
            relay.links += existing
            unenrolled.useAccount(client = alice.transport.endpoint)
            val coordinator = PairingCoordinator(
                unenrolled.chatStore, unenrolled.e2ee, unenrolled.protector, unenrolled.clock, TEST_ORIGIN,
                PairingRouteCoordinator(alice.transport, alice.transport.endpoint, TEST_ORIGIN),
            )
            val routed = runBlocking { coordinator.retryPairingRoute(done.id) }.ok()
            assertEquals(Route.Active, routed.route)
            assertFalse(routed.linkOwned)
            assertNotNull(routed.linkId)
            assertEquals(PairingStage.Paired, routed.stage)
        }
    }

    @Test
    fun unknownContactCannotBeRepaired() {
        TestParty(relay = relay, routeOnly = true).use { carol ->
            val result = carol.coordinator.startPairing(PairingMode.RouteOnly, UUID.randomUUID().toString())
            assertEquals(ErrorCode.Invalid, result.rejected().code)
        }
    }
}
