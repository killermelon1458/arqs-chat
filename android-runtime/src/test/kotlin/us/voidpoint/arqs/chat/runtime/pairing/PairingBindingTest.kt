package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.e2ee.store.RelationshipState
import java.time.Instant
import java.util.UUID

/** Exact review binding: every protected field is re-checked at approval (plan step 3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingBindingTest {
    private val alice = TestParty()
    private val bob = TestParty()

    @After fun tearDown() { alice.close(); bob.close() }

    private fun review(source: PairingSource = PairingSource.Paste): PairingSession =
        bob.import(alice.export(alice.start(PairingMode.Combined)), source)

    private fun assertNoTrust(party: TestParty) =
        assertTrue(party.e2ee.relationships().none { it.state == RelationshipState.ACTIVE })

    private fun rewrap(
        session: PairingSession,
        change: (PairingArtifact.Invitation) -> PairingArtifact,
    ): String {
        val parsed = PairingArtifactCodec().decode(session.wrapperText!!) as PairingArtifact.Invitation
        return PairingArtifactCodec().encode(change(parsed))
    }

    @Test
    fun everyMutatedSessionOrWrapperFieldFailsClosed() {
        val session = review()
        val otherInvitation = alice.e2ee.createInvitation().text()
        val route = PairingArtifactCodec().decode(session.wrapperText!!).route!!
        val mutations: Map<String, PairingSession> = mapOf(
            "missing wrapper" to session.copy(wrapperText = null),
            "malformed wrapper" to session.copy(wrapperText = "arqschat1:!!"),
            "artifact bytes" to session.copy(invitationText = otherInvitation),
            "wrapper artifact" to session.copy(wrapperText = rewrap(session) { it.copy(e2eeArtifact = otherInvitation) }),
            "exchange" to session.copy(exchangeId = UUID.randomUUID()),
            "wrapper exchange" to session.copy(wrapperText = rewrap(session) { it.copy(exchangeId = UUID.randomUUID()) }),
            "mode" to session.copy(mode = PairingMode.IdentityOnly),
            "display hint" to session.copy(wrapperText = rewrap(session) { it.copy(displayName = "Mallory") }),
            "kind" to session.copy(wrapperText = rewrap(session) {
                PairingArtifact.Response(it.exchangeId, it.exchangeId, it.mode, null, it.e2eeArtifact, it.route)
            }),
            "origin" to session.copy(origin = "https://other.example"),
            "endpoint" to session.copy(offeredEndpoint = UUID.randomUUID().toString()),
            "wrapper endpoint" to session.copy(wrapperText = rewrap(session) {
                it.copy(route = route.copy(endpoint = UUID.randomUUID()))
            }),
            "fingerprint" to session.copy(offeredFingerprint = bob.identity),
            "wrapper fingerprint removed" to session.copy(wrapperText = rewrap(session) {
                it.copy(route = route.copy(fingerprint = null))
            }),
            "link code" to session.copy(linkOfferCode = "OTHERCODE"),
            "wrapper link code" to session.copy(wrapperText = rewrap(session) {
                it.copy(route = route.copy(linkCode = "OTHERCODE"))
            }),
        )
        for ((name, mutated) in mutations) {
            bob.coordinator.store.save(mutated)
            val result = bob.approveResult(mutated, alice)
            assertTrue("$name was accepted", result is PairingResult.Rejected)
            assertNoTrust(bob)
        }
        // The unmodified session still approves.
        bob.coordinator.store.save(session)
        assertEquals(PairingStage.Paired, bob.approve(session, alice).stage)
    }

    @Test
    fun forwardedAndCameraReviewsApprove() {
        for (source in PairingSource.values()) {
            val carol = TestParty()
            try {
                val session = carol.import(alice.export(alice.start(PairingMode.IdentityOnly)), source)
                assertEquals(source, session.source)
                assertEquals(PairingStage.Paired, carol.approve(session, alice).stage)
            } finally {
                carol.close()
            }
        }
    }

    @Test
    fun staleReviewIsRejectedAndReimportDoesNotRefreshIt() {
        val wrapper = alice.export(alice.start(PairingMode.Combined))
        val session = bob.import(wrapper)
        assertEquals(Instant.ofEpochMilli(bob.clock.nowMillis + 600_000), session.expiresAt)

        bob.clock.nowMillis += 300_000
        assertEquals(session.id, bob.import(wrapper).id)
        assertEquals(session.expiresAt, bob.import(wrapper).expiresAt)

        bob.clock.nowMillis += 300_000
        assertEquals(ErrorCode.Expired, bob.approveResult(session, alice).rejected().code)
        assertEquals(ErrorCode.Expired, bob.coordinator.importPairing(wrapper, PairingSource.Paste).rejected().code)
        assertNoTrust(bob)
    }

    @Test
    fun responseForAnotherExchangeOrReferenceIsRejected() {
        val start = alice.start(PairingMode.Combined)
        val paired = bob.approve(bob.import(alice.export(start)), alice)
        val response = PairingArtifactCodec().decode(pairingText(bob.export(paired))) as PairingArtifact.Response
        for (bad in listOf(
            response.copy(reference = null),
            response.copy(reference = UUID.randomUUID()),
            response.copy(exchangeId = UUID.randomUUID(), reference = UUID.randomUUID()),
            response.copy(route = response.route!!.copy(linkCode = "FRESHCODE")),
        )) {
            val result = alice.coordinator.importPairing(
                pairingBytes(PairingArtifactCodec().encode(bad)), PairingSource.Paste,
            )
            assertEquals(ErrorCode.PairingMismatch, result.rejected().code)
        }
        val imported = alice.import(bob.export(paired))
        assertEquals(PairingStage.Paired, alice.approve(imported, bob).stage)
    }
}
