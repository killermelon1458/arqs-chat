package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.util.UUID

/** Permanently unreadable rows are set aside explicitly, never deleted (PAIR-R4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingQuarantineTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    private fun payload(party: TestParty, rowId: String): ByteArray? =
        party.chatStore.inTransaction { party.chatStore.pairingSessionDao().session(rowId)?.protectedPayload }

    private fun write(party: TestParty, rowId: String, bytes: ByteArray) = party.chatStore.inTransaction {
        party.chatStore.pairingSessionDao().saveSession(PairingSessionEntity(rowId, bytes))
    }

    private fun rowId(session: PairingSession) = session.id.value.toString()

    /** Authenticates under its identifier but does not decode. */
    private fun corrupt(party: TestParty, session: PairingSession): ByteArray {
        val bytes = party.protector.wrap("not a session".toByteArray(), rowId(session).toByteArray())
        write(party, rowId(session), bytes)
        return bytes
    }

    private fun quarantine(party: TestParty, rowId: String): QuarantinedSession =
        (party.coordinator.quarantineSession(rowId) as Admission.Accepted<QuarantinedSession>).value

    private fun refusal(party: TestParty, rowId: String) =
        (party.coordinator.quarantineSession(rowId) as Admission.Rejected).error

    private fun states(party: TestParty) = party.e2ee.relationships().map { it.state }

    /** Identity-only pairing approved on [responder]'s side only. */
    private fun respond(initiator: TestParty, responder: TestParty): PairingSession {
        val invitation = initiator.export(initiator.start(PairingMode.IdentityOnly))
        return responder.approve(responder.import(invitation), initiator)
    }

    @Test
    fun onlyPermanentlyUnreadableRowsCanBeQuarantined() {
        val session = alice.start(PairingMode.IdentityOnly)
        assertEquals(ErrorCode.Invalid, refusal(alice, rowId(session)).code)
        assertEquals(ErrorCode.Invalid, refusal(alice, UUID.randomUUID().toString()).code)

        val before = payload(alice, rowId(session))!!
        alice.protector.unwrapFailure = false
        val error = refusal(alice, rowId(session))
        assertEquals(ErrorCode.KeyUnavailable, error.code)
        assertTrue(error.retryable)
        assertTrue(alice.coordinator.recoverPending().quarantined.isEmpty())
        assertArrayEquals(before, payload(alice, rowId(session)))

        alice.protector.unwrapFailure = null
        alice.restart()
        assertEquals(listOf(session.id), alice.coordinator.recoverPending().sessions.map { it.id })
        assertArrayEquals(before, payload(alice, rowId(session)))
    }

    @Test
    fun quarantineIsAuditableIdempotentDurableAndKeepsTheRow() {
        val session = alice.startRouted()
        val bytes = corrupt(alice, session)
        val surfaced = alice.coordinator.recoverPending().unreadable.single()
        assertEquals(rowId(session), surfaced.rowId)

        val record = quarantine(alice, surfaced.rowId)
        assertEquals(UnreadableSession.Corrupt, record.reason)
        assertEquals(session.id, record.sessionId)
        assertEquals(alice.clock.nowMillis(), record.quarantinedAtMs)
        for (secret in listOf(session.invitationText!!, session.linkOfferCode!!)) {
            assertFalse(record.toString().contains(secret))
        }

        alice.clock.nowMillis += 60_000
        alice.restart()
        assertEquals(record, quarantine(alice, rowId(session)))
        val recovery = alice.coordinator.recoverPending()
        assertTrue(recovery.unreadable.isEmpty())
        assertEquals(listOf(record), recovery.quarantined)
        assertEquals(listOf(record), alice.coordinator.publishRecovered().quarantined)
        assertArrayEquals(bytes, payload(alice, rowId(session)))
    }

    @Test
    fun rejectedKeysAndDamagedIdentifiersCanBeQuarantined() {
        val first = alice.start(PairingMode.IdentityOnly)
        val second = alice.start(PairingMode.IdentityOnly)
        write(alice, rowId(first), payload(alice, rowId(second))!!)
        write(alice, "not-a-uuid", byteArrayOf(1))

        assertEquals(UnreadableSession.KeyRejected, quarantine(alice, rowId(first)).reason)
        assertEquals(null, quarantine(alice, "not-a-uuid").sessionId)
        val recovery = alice.coordinator.recoverPending()
        assertEquals(listOf(second.id), recovery.sessions.map { it.id })
        assertTrue(recovery.unreadable.isEmpty())
        assertEquals(2, recovery.quarantined.size)
    }

    @Test
    fun aRowThatReadsAgainIsNoLongerQuarantined() {
        val session = alice.start(PairingMode.IdentityOnly)
        val original = payload(alice, rowId(session))!!
        corrupt(alice, session)
        quarantine(alice, rowId(session))

        write(alice, rowId(session), original)
        val recovery = alice.coordinator.recoverPending()
        assertEquals(listOf(session.id), recovery.sessions.map { it.id })
        assertTrue(recovery.quarantined.isEmpty())
    }

    @Test
    fun unmatchedResponsesStopReportingStorageFailure() {
        val lost = alice.startRouted()
        val response = bob.export(bob.approve(bob.import(alice.export(lost)), alice))
        corrupt(alice, lost)
        assertEquals(
            ErrorCode.StorageUnavailable,
            alice.coordinator.importPairing(response, PairingSource.Paste).rejected().code,
        )
        quarantine(alice, rowId(lost))
        assertEquals(
            ErrorCode.PairingMismatch,
            alice.coordinator.importPairing(response, PairingSource.Paste).rejected().code,
        )
    }

    @Test
    fun trustThatExistedStaysContestedUntilTheUserEndsIt() {
        val paired = respond(alice, bob)
        assertEquals(RelationshipOwnership.Owned, paired.relationshipOwnership)
        val damaged = bob.start(PairingMode.IdentityOnly)
        corrupt(bob, damaged)
        quarantine(bob, rowId(damaged))

        bob.coordinator.discardPending(paired.id).ok()
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
        val trust = (bob.coordinator.unpublishedTrust() as Admission.Accepted<List<UnpublishedTrust>>).value.single()
        assertTrue(
            bob.coordinator.revokeUnpublishedTrust(trust.relationshipId, trust.peerFingerprint) is Admission.Accepted,
        )
        assertEquals(listOf(RelationshipState.REVOKED), states(bob))
    }

    @Test
    fun laterRelationshipsAreOwnedAndCleanableOnlyAfterQuarantine() {
        val damaged = bob.start(PairingMode.IdentityOnly)
        corrupt(bob, damaged)
        val blocked = respond(alice, bob)
        assertEquals(RelationshipOwnership.Unknown, blocked.relationshipOwnership)

        quarantine(bob, rowId(damaged))
        TestParty().use { carol ->
            val paired = respond(carol, bob)
            assertEquals(RelationshipOwnership.Owned, paired.relationshipOwnership)
            bob.coordinator.discardPending(paired.id).ok()
            val revoked = bob.e2ee.relationships().single { it.state == RelationshipState.REVOKED }
            assertEquals(carol.identity, revoked.peerIdentityId.toHex())
        }
    }

    /** Bob's redemption commits but its answer is lost, so the link is known only by endpoints. */
    private fun abandonUncertainRoute(): PairingSession {
        val bobPaired = bob.approve(bob.import(alice.export(alice.startRouted())), alice)
        bob.transport!!.redeemFailure = TransportFailure.Uncertain
        bob.transport.redeemCommits = true
        bob.transport.onRedeem = { bob.transport.listFailure = TransportFailure.Temporary }
        bob.routeResult(bobPaired)
        bob.transport.onRedeem = {}
        bob.transport.listFailure = null
        bob.coordinator.keepIdentityOnly(bobPaired.id).ok()
        return bobPaired
    }

    private fun cleanUp(session: PairingSession) = runBlocking { bob.coordinator.retryCleanup(session.id) }

    @Test
    fun aContestedDiscoveredLinkIsKeptAndRecordedSoCleanupCanFinish() {
        val damaged = bob.start(PairingMode.IdentityOnly)
        val abandoned = abandonUncertainRoute()
        corrupt(bob, damaged)
        assertEquals(ErrorCode.CleanupPending, cleanUp(abandoned).rejected().code)
        assertEquals(1, relay.links.size)

        quarantine(bob, rowId(damaged))
        val done = cleanUp(abandoned).ok()
        assertFalse(done.needsCleanup())
        assertEquals(Route.Missing, done.route)
        assertEquals(setOf(relay.links.single().id.toString()), done.retainedLinkIds)
        assertEquals(0, bob.transport!!.revokeCalls)
        bob.restart()
        assertEquals(done.retainedLinkIds, bob.session(abandoned).retainedLinkIds)
    }

    @Test
    fun sessionsStartedAfterQuarantineCleanUpTheirLinksNormally() {
        val damaged = bob.start(PairingMode.IdentityOnly)
        corrupt(bob, damaged)
        assertNotNull(quarantine(bob, rowId(damaged)))

        val abandoned = abandonUncertainRoute()
        val done = cleanUp(abandoned).ok()
        assertTrue(done.retainedLinkIds.isEmpty())
        assertTrue(relay.links.isEmpty())
    }
}
