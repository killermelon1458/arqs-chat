package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertEquals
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
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.util.UUID

/** Approval intent and reconciliation across the two independently committed stores (step 6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingReplacementTest {
    private val bob = TestParty()
    private val alice = TestParty()
    private val newAlice = TestParty()
    private val contactId = UUID.randomUUID().toString()

    @After fun tearDown() { bob.close(); alice.close(); newAlice.close() }

    private fun state(party: TestParty, id: RelationshipId) =
        party.e2ee.relationships().single { it.relationshipId == id }.state

    private fun activeCount(party: TestParty) =
        party.e2ee.relationships().count { it.state == RelationshipState.ACTIVE }

    private fun offer(from: TestParty): PairingSession =
        bob.import(from.export(from.start(PairingMode.IdentityOnly)))

    /** Bob trusts Alice and has her published as a contact. */
    private fun existingTrust(): RelationshipId {
        val relationship = bob.approve(offer(alice), alice).relationshipId!!
        bob.chatStore.installationDao().insertContact(
            ContactEntity(
                id = contactId, identityId = alice.identity, activeIdentityId = alice.identity,
                relationshipId = relationship.toHex(), conversationId = "conversation", peerName = null,
                sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified,
                blocked = false, muted = false, pairingState = PairingState.Paired,
                createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
            ),
        )
        return relationship
    }

    @Test
    fun failureBeforeIntentIsRecordedNeverReachesTheEngine() {
        val old = existingTrust()
        val session = offer(newAlice)
        bob.protector.wrapFailure = false
        assertEquals(ErrorCode.KeyUnavailable, bob.approveResult(session, newAlice, contactId).rejected().code)
        assertEquals(RelationshipState.ACTIVE, state(bob, old))
        assertEquals(1, activeCount(bob))
    }

    @Test
    fun upstreamRejectionPreservesOldTrust() {
        val old = existingTrust()
        val session = offer(newAlice)
        // Without naming the contact, the same peer identity conflicts with the ACTIVE relationship.
        val again = offer(alice)
        assertTrue(bob.approveResult(again, alice) is PairingResult.Rejected)
        assertEquals(RelationshipState.ACTIVE, state(bob, old))
        assertEquals(PairingStage.Review, bob.coordinator.session(session.id)!!.stage)
    }

    @Test
    fun replacementSurvivesFailedCompletionRecordAndRestart() {
        val old = existingTrust()
        val session = offer(newAlice)
        bob.protector.wrapsBeforeFailure = 1
        bob.protector.wrapFailure = false
        assertTrue(bob.approveResult(session, newAlice, contactId) is PairingResult.Rejected)

        // The engine committed; the new relationship is kept, not compensated away.
        assertEquals(RelationshipState.REVOKED, state(bob, old))
        assertEquals(1, activeCount(bob))

        bob.protector.wrapFailure = null
        bob.restart()
        bob.clock.nowMillis += 60 * 60 * 1000
        val recovered = bob.coordinator.recoverPending().sessions.single { it.id == session.id }
        assertNotNull(recovered.approval)

        // A different replacement choice cannot be applied to a committed approval.
        assertEquals(ErrorCode.ReplacementRequired, bob.approveResult(recovered, newAlice).rejected().code)
        val finished = bob.approve2(recovered, newAlice)
        assertEquals(PairingStage.Paired, finished.stage)
        assertNotNull(finished.responseText)
        assertTrue(finished.replacing)
        assertEquals(old.toHex(), finished.approval!!.replaceRelationshipId)
        assertEquals(RelationshipOwnership.Owned, finished.relationshipOwnership)
        assertEquals(1, activeCount(bob))
    }

    private fun TestParty.approve2(session: PairingSession, peer: TestParty) =
        approveResult(session, peer, contactId).ok()

    @Test
    fun initiatorReconcilesACommittedCompletion() {
        val start = alice.start(PairingMode.IdentityOnly)
        val response = bob.export(bob.approve(bob.import(alice.export(start)), alice))
        val session = alice.import(response)
        alice.protector.wrapsBeforeFailure = 1
        alice.protector.wrapFailure = false
        assertTrue(alice.approveResult(session, bob) is PairingResult.Rejected)
        assertEquals(1, activeCount(alice))
        alice.protector.wrapFailure = null
        alice.restart()

        assertEquals(session.id, alice.import(response).id)
        val finished = alice.approve(alice.coordinator.session(session.id)!!, bob)
        assertEquals(PairingStage.Paired, finished.stage)
        assertEquals(RelationshipOwnership.Owned, finished.relationshipOwnership)
        assertEquals(1, activeCount(alice))
    }

    @Test
    fun discardingAnUnfinishedCommittedApprovalRevokesOnlyItsOwnRelationship() {
        val old = existingTrust()
        val session = offer(newAlice)
        bob.protector.wrapsBeforeFailure = 1
        bob.protector.wrapFailure = false
        bob.approveResult(session, newAlice)
        bob.protector.wrapFailure = null

        bob.coordinator.discardPending(session.id)
        assertEquals(RelationshipState.ACTIVE, state(bob, old))
        assertEquals(1, activeCount(bob))
    }

    @Test
    fun refusedApprovalLeavesNoIntent() {
        existingTrust()
        val again = offer(alice)
        assertTrue(bob.approveResult(again, alice) is PairingResult.Rejected)
        assertEquals(null, bob.coordinator.session(again.id)!!.approval)
    }

    @Test
    fun contestedResponderOwnershipSurvivesBothDiscardsAndRestart() {
        val first = offer(newAlice)
        val second = offer(newAlice)
        // Both approvals are recorded; the engine commits the second but neither record completes.
        bob.coordinator.store.save(first.copy(approval = ApprovalIntent(null, null, emptySet())))
        bob.protector.wrapsBeforeFailure = 1
        bob.protector.wrapFailure = false
        bob.approveResult(second, newAlice)
        bob.protector.wrapFailure = null

        val relationship = bob.e2ee.relationships().single { it.state == RelationshipState.ACTIVE }.relationshipId
        val secondDiscarded = bob.coordinator.discardPending(second.id).ok()
        assertEquals(PairingStage.Cancelled, secondDiscarded.stage)
        assertEquals(relationship, secondDiscarded.relationshipId)
        assertEquals(RelationshipOwnership.Unknown, secondDiscarded.relationshipOwnership)

        bob.restart()
        assertEquals(relationship, bob.coordinator.session(second.id)!!.relationshipId)
        bob.coordinator.discardPending(first.id).ok()
        assertEquals(1, activeCount(bob))
        assertEquals(RelationshipState.ACTIVE, state(bob, relationship))
    }

    @Test
    fun duplicateArtifactRetryDoesNotCreateOrOwnASecondRelationship() {
        val wrapper = alice.export(alice.start(PairingMode.IdentityOnly))
        val first = bob.import(wrapper)
        val relationship = bob.approve(first, alice).relationshipId!!
        // Re-import of an approved artifact returns the same session.
        assertEquals(first.id, bob.coordinator.importPairing(wrapper, PairingSource.Paste).ok().id)
        assertEquals(1, activeCount(bob))
        assertEquals(RelationshipState.ACTIVE, state(bob, relationship))
    }
}
