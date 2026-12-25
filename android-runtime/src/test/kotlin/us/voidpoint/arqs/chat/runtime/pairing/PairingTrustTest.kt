package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.util.UUID

/** User-controlled identity trust: one explicit confirmation over unchanged cryptographic checks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingTrustTest {
    private val alice = TestParty()
    private val bob = TestParty()

    @After fun tearDown() { alice.close(); bob.close() }

    private fun invitation() = alice.export(alice.start(PairingMode.IdentityOnly))

    private fun approve(party: TestParty, session: PairingSession) =
        party.coordinator.approvePairing(session.id, session.review!!, null)

    @Test
    fun importingFromAnySourceNeverEstablishesTrust() {
        for (source in PairingSource.entries) {
            val review = bob.import(invitation(), source)
            assertEquals(PairingStage.Review, review.stage)
            assertNull(review.approval)
            assertNull(review.peerConfirmation)
            assertEquals(alice.identity, review.toView().fingerprint)
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
    }

    @Test
    fun oneConfirmationOnEachSidePairsFromAnySource() {
        for (source in PairingSource.entries) {
            val carol = TestParty()
            val dave = TestParty()
            try {
                val start = carol.start(PairingMode.IdentityOnly)
                val accepted = approve(dave, dave.import(carol.export(start), source)).ok()
                val completed = approve(carol, carol.import(dave.export(accepted), source)).ok()
                assertEquals(accepted.relationshipId, completed.relationshipId)
                // Identity-only has no link, so there is no success to wait for.
                assertNull(accepted.peerConfirmation)
                assertFalse(completed.toView().awaitingPeer || completed.toView().peerConfirmed)
            } finally {
                carol.close(); dave.close()
            }
        }
    }

    @Test
    fun approvalDoesNotBypassWrapperBindingSignatureOrExpiry() {
        val wrapper = invitation()
        val decoded = PairingArtifactCodec().decode(pairingText(wrapper)) as PairingArtifact.Invitation
        val signed = decoded.e2eeArtifact!!
        val position = signed.length - 8
        val altered = signed.substring(0, position) + (if (signed[position] == 'A') 'B' else 'A') +
            signed.substring(position + 1)
        val forged = pairingBytes(PairingArtifactCodec().encode(decoded.copy(e2eeArtifact = altered)))
        assertTrue(bob.coordinator.importPairing(forged, PairingSource.Camera) is PairingResult.Rejected)

        val review = bob.import(wrapper, PairingSource.Camera)
        bob.coordinator.store.save(review.copy(invitationText = altered))
        assertTrue(approve(bob, review) is PairingResult.Rejected)
        bob.coordinator.store.save(review)
        bob.clock.nowMillis += 11 * 60_000
        assertEquals(ErrorCode.Expired, approve(bob, review).rejected().code)
        assertTrue(bob.e2ee.relationships().isEmpty())
    }

    @Test
    fun theArtifactCarriesTheOwnNameAsAnUnverifiedHint() {
        alice.chatStore.installationDao().insertInstallation(installation("Alice"))
        bob.chatStore.installationDao().insertInstallation(installation("Bob"))
        val start = alice.start(PairingMode.IdentityOnly)
        val review = bob.import(alice.export(start))
        assertEquals("Alice", review.toView().displayHint)
        val accepted = approve(bob, review).ok()
        assertEquals("Bob", alice.import(bob.export(accepted)).toView().displayHint)
    }

    private fun installation(name: String) = us.voidpoint.arqs.chat.runtime.storage.InstallationEntity(
        id = 1, identityStatus = us.voidpoint.arqs.chat.runtime.storage.IdentityStatus.Available,
        enrollmentStatus = EnrollmentStatus.Unconfigured, displayName = name, avatarRef = null,
        displayNameRevision = 1, appearance = us.voidpoint.arqs.chat.runtime.storage.Appearance.System,
        accent = null, sendReadReceipts = true, notificationPreviews = true, activeServerId = null, updatedAtMs = 1,
    )

    /** Sessions saved by earlier builds name a trust method and carry no confirmation state. */
    @Test
    fun aSessionSavedWithATrustMethodIsStillReadable() {
        val paired = approve(bob, bob.import(invitation())).ok()
        val store = bob.coordinator.store
        val write = store.javaClass.getDeclaredMethod("serializeSession", PairingSession::class.java)
        val read = store.javaClass.getDeclaredMethod("deserializeSession", String::class.java)
        write.isAccessible = true
        read.isAccessible = true
        val current = write.invoke(store, paired) as String
        val earlier = current.dropLast(1) + ",\"trust_method\":\"TrustedChannel\"}"
        assertEquals(paired, read.invoke(store, earlier))
    }

    @Test
    fun aKnownPeerNeedsAnExplicitReplacement() {
        val first = approve(bob, bob.import(invitation())).ok()
        val again = bob.import(invitation())
        assertEquals(ErrorCode.ReplacementRequired, approve(bob, again).rejected().code)
        assertNull(bob.session(again).approval)
        val active = bob.e2ee.relationships().single { it.state == RelationshipState.ACTIVE }
        assertEquals(first.relationshipId, active.relationshipId)
        assertTrue(
            bob.coordinator.approvePairing(again.id, again.review!!, ContactId(UUID.randomUUID()))
                is PairingResult.Rejected,
        )
    }

    @Test
    fun anUnfinishedApprovalDoesNotAdoptAnotherSessionsRelationship() {
        val stalled = bob.import(invitation())
        val other = bob.import(invitation())
        // The durable state left by a crash after recording intent and before the engine call.
        bob.coordinator.store.save(stalled.copy(approval = ApprovalIntent(null, null, emptySet())))
        val paired = approve(bob, other).ok()
        assertEquals(ErrorCode.ReplacementRequired, approve(bob, stalled).rejected().code)
        bob.coordinator.discardPending(stalled.id).ok()
        assertEquals(
            listOf(paired.relationshipId),
            bob.e2ee.relationships().filter { it.state == RelationshipState.ACTIVE }.map { it.relationshipId },
        )
    }
}
