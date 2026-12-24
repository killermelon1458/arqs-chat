package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertEquals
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
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.util.UUID

/** User-selected identity trust: three explicit methods over unchanged cryptographic checks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingTrustTest {
    private val alice = TestParty()
    private val bob = TestParty()

    @After fun tearDown() { alice.close(); bob.close() }

    private fun invitation() = alice.export(alice.start(PairingMode.IdentityOnly))

    private fun approve(
        party: TestParty, session: PairingSession, method: TrustMethod, typed: String? = null,
    ) = party.coordinator.approvePairing(session.id, session.review!!, method, typed, null)

    @Test
    fun importingFromAnySourceNeverEstablishesTrust() {
        for (source in PairingSource.values()) {
            val review = bob.import(invitation(), source)
            assertEquals(PairingStage.Review, review.stage)
            assertNull(review.trustMethod)
            assertNull(review.approval)
            assertEquals(alice.identity, review.toView().fingerprint)
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
    }

    @Test
    fun trustedChannelNeedsNoComparisonOnEitherSideAndIsRecorded() {
        for (source in listOf(PairingSource.Paste, PairingSource.File)) {
            val carol = TestParty()
            val dave = TestParty()
            try {
                val start = carol.start(PairingMode.IdentityOnly)
                val received = dave.import(carol.export(start), source)
                val accepted = dave.coordinator.approvePairing(
                    received.id, received.review!!, Verification.TrustedChannel, null, null,
                ).ok()
                val response = carol.import(dave.export(accepted), source)
                val completed = carol.coordinator.approvePairing(
                    response.id, response.review!!, Verification.TrustedChannel, null, null,
                ).ok()
                assertEquals(accepted.relationshipId, completed.relationshipId)
                dave.restart()
                assertEquals(TrustMethod.TrustedChannel, dave.session(accepted).trustMethod)
                assertEquals(TrustMethod.TrustedChannel, carol.session(completed).trustMethod)
            } finally {
                carol.close(); dave.close()
            }
        }
    }

    @Test
    fun directDeviceNeedsACameraScanAndNoComparison() {
        val wrapper = invitation()
        for (source in listOf(PairingSource.Paste, PairingSource.File)) {
            val review = bob.import(wrapper, source)
            assertEquals(ErrorCode.VerificationRequired, approve(bob, review, TrustMethod.DirectDevice).rejected().code)
            bob.coordinator.declinePairing(review.id)
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
        val scanned = bob.import(wrapper, PairingSource.Camera)
        // The contract-typed entry point maps in-person to the same method.
        val paired = bob.coordinator.approvePairing(
            scanned.id, scanned.review!!, Verification.InPerson, null, null,
        ).ok()
        assertEquals(TrustMethod.DirectDevice, paired.trustMethod)
    }

    @Test
    fun selectedComparisonRequiresTheCompleteFingerprint() {
        val review = bob.import(invitation())
        for (typed in listOf(null, "", "  ", alice.identity.dropLast(1), bob.identity)) {
            assertEquals(
                ErrorCode.VerificationRequired,
                approve(bob, review, TrustMethod.IndependentFingerprint, typed).rejected().code,
            )
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
        val copied = alice.identity.uppercase().chunked(4).joinToString(" ")
        approve(bob, review, TrustMethod.IndependentFingerprint, copied).ok()
    }

    @Test
    fun aSuppliedFingerprintMustMatchUnderEveryMethod() {
        val review = bob.import(invitation(), PairingSource.Camera)
        for (method in TrustMethod.entries) {
            assertEquals(method.name, ErrorCode.VerificationRequired, approve(bob, review, method, bob.identity).rejected().code)
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
        approve(bob, review, TrustMethod.TrustedChannel, alice.identity.chunked(8).joinToString(":")).ok()
    }

    @Test
    fun noMethodBypassesWrapperBindingSignatureOrExpiry() {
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
        for (method in TrustMethod.entries) {
            assertTrue(method.name, approve(bob, review, method, alice.identity) is PairingResult.Rejected)
        }
        bob.coordinator.store.save(review)
        bob.clock.nowMillis += 11 * 60_000
        for (method in TrustMethod.entries) {
            assertEquals(method.name, ErrorCode.Expired, approve(bob, review, method, alice.identity).rejected().code)
        }
        assertTrue(bob.e2ee.relationships().isEmpty())
    }

    @Test
    fun aKnownPeerNeedsAnExplicitReplacement() {
        val first = approve(bob, bob.import(invitation()), TrustMethod.TrustedChannel).ok()
        val again = bob.import(invitation())
        assertEquals(
            ErrorCode.ReplacementRequired, approve(bob, again, TrustMethod.TrustedChannel).rejected().code,
        )
        assertNull(bob.session(again).approval)
        assertNull(bob.session(again).trustMethod)
        val active = bob.e2ee.relationships().single { it.state == RelationshipState.ACTIVE }
        assertEquals(first.relationshipId, active.relationshipId)
        assertTrue(
            bob.coordinator.approvePairing(
                again.id, again.review!!, TrustMethod.TrustedChannel, null, ContactId(UUID.randomUUID()),
            ) is PairingResult.Rejected,
        )
    }

    @Test
    fun anUnfinishedApprovalDoesNotAdoptAnotherSessionsRelationship() {
        val stalled = bob.import(invitation())
        val other = bob.import(invitation())
        // The durable state left by a crash after recording intent and before the engine call.
        bob.coordinator.store.save(stalled.copy(approval = ApprovalIntent(null, null, emptySet())))
        val paired = approve(bob, other, TrustMethod.TrustedChannel).ok()
        assertEquals(
            ErrorCode.ReplacementRequired, approve(bob, stalled, TrustMethod.TrustedChannel).rejected().code,
        )
        bob.coordinator.discardPending(stalled.id).ok()
        assertEquals(
            listOf(paired.relationshipId),
            bob.e2ee.relationships().filter { it.state == RelationshipState.ACTIVE }.map { it.relationshipId },
        )
    }
}
