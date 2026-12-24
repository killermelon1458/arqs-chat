package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingRole
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.contract.ReviewHandle
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.chat.runtime.storage.Trust as StorageTrust
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import us.voidpoint.arqs.e2ee.store.RelationshipState
import us.voidpoint.arqs.e2ee.store.SecurityStore
import us.voidpoint.arqs.e2ee.store.StoreException
import us.voidpoint.arqs.e2ee.store.TransactionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingCoordinatorTest {

    private class TestKeyProtector : KeyProtector {
        private val entries = Collections.synchronizedMap(linkedMapOf<String, ByteArray>())
        private var next = 0L

        override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val id = next.toString()
            next += 1
            entries[id] = plaintext.copyOf()
            return id.toByteArray(StandardCharsets.UTF_8)
        }

        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray {
            return entries[String(wrapped, StandardCharsets.UTF_8)]
                ?: throw KeyUnavailableException(true, "wrapped key is unknown to the test double")
        }
    }

    private data class Party(
        val storageFixture: StorageTestFixture,
        val chatStore: ChatStore,
        val e2ee: ChatE2ee,
        val clock: FakePairingClock,
        val coordinator: PairingCoordinator,
        val localIdentityId: String,
    ) {
        fun close() = storageFixture.close()
    }

    private fun newParty(origin: String = "https://chat.example"): Party {
        val storageFixture = StorageTestFixture()
        val chatStore: ChatStore = storageFixture.open()
        val store: SecurityStore = ChatE2eeSecurityStore(chatStore)
        val protector = TestKeyProtector()
        val e2ee = ChatE2ee(
            store = store,
            protector = protector,
            context = ApplicationContext.of(APPLICATION_CONTEXT),
            config = E2eeConfig.defaults(),
            clock = E2eeClock.system(),
        )
        val localIdentityId = e2ee.initializeIdentity()
        val clock = FakePairingClock(System.currentTimeMillis())
        val coordinator = PairingCoordinator(chatStore, e2ee, protector, clock, origin)
        return Party(storageFixture, chatStore, e2ee, clock, coordinator, localIdentityId)
    }

    // ========================================================================
    // Session start
    // ========================================================================

    @Test
    fun startPairingIdentityOnlyCreatesSessionAndInvitation() {
        val alice = newParty()
        try {
            val result = alice.coordinator.startPairing(PairingMode.IdentityOnly, null)
            assertTrue(result is PairingResult.Ok)
            val session = (result as PairingResult.Ok).session
            assertEquals(PairingMode.IdentityOnly, session.mode)
            assertEquals(PairingRole.Initiator, session.role)
            assertEquals(PairingStage.IdentityOnly, session.stage)
            assertNotNull(session.invitationText)
            assertNotNull(session.invitationId)
            assertTrue(session.expiresAt!!.toEpochMilli() > alice.clock.nowMillis)
            assertEquals("https://chat.example", session.origin)
            assertNull(session.relationshipId)
        } finally {
            alice.close()
        }
    }

    @Test
    fun startPairingCombinedCreatesInvitation() {
        val alice = newParty()
        try {
            val result = alice.coordinator.startPairing(PairingMode.Combined, null)
            assertTrue(result is PairingResult.Ok)
            val session = (result as PairingResult.Ok).session
            assertEquals(PairingStage.Invitation, session.stage)
            assertNotNull(session.invitationText)
            assertNotNull(session.invitationId)
        } finally {
            alice.close()
        }
    }

    @Test
    fun startPairingRouteOnlyCreatesNoE2eeInvitation() {
        val alice = newParty()
        try {
            val result = alice.coordinator.startPairing(PairingMode.RouteOnly, null)
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.Unsupported, (result as PairingResult.Rejected).error.code)
            assertTrue(alice.coordinator.store.listPending().isEmpty())
        } finally {
            alice.close()
        }
    }

    // ========================================================================
    // Import (responder side)
    // ========================================================================

    @Test
    fun importPairingValidInvitationCreatesReviewSession() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            assertTrue(aliceStart is PairingResult.Ok)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val export = alice.coordinator.exportPairing(aliceSession.id)
            assertTrue(export is Admission.Accepted)
            val wrapper = (export as Admission.Accepted<*>).value as PairingBytes

            val importResult = bob.coordinator.importPairing(wrapper, PairingSource.Camera)
            assertTrue(importResult is PairingResult.Ok)
            val session = (importResult as PairingResult.Ok).session
            assertEquals(PairingStage.Review, session.stage)
            assertEquals(PairingRole.Responder, session.role)
            assertEquals(alice.localIdentityId, session.expectedPeerIdentityId)
            assertEquals(PairingMode.Combined, session.mode)
            assertEquals("https://chat.example", session.origin)
            assertNotNull(session.review)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun importPairingWrongOriginRejected() {
        val alice = newParty()
        val bob = newParty()
        try {
            val created = alice.e2ee.createInvitation()
            val artifact = PairingArtifact.Invitation(
                exchangeId = UUID.randomUUID(),
                mode = PairingMode.Combined,
                displayName = null,
                e2eeArtifact = created.text(),
                route = RouteSection(
                    origin = "https://evil.example",
                    endpoint = null,
                    fingerprint = null,
                    linkCode = null,
                ),
            )
            val text = PairingArtifactCodec().encode(artifact)
            val result = bob.coordinator.importPairing(PairingBytes(text.toByteArray(Charsets.UTF_8)), PairingSource.Camera)
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.WrongOrigin, (result as PairingResult.Rejected).error.code)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun importPairingRouteOnlyRejectedUntilReviewedImplementationExists() {
        val alice = newParty()
        val bob = newParty()
        try {
            val created = alice.e2ee.createInvitation()
            val artifact = PairingArtifact.Invitation(
                exchangeId = UUID.randomUUID(),
                mode = PairingMode.RouteOnly,
                displayName = null,
                e2eeArtifact = created.text(),
                route = RouteSection(
                    origin = "https://chat.example",
                    endpoint = UUID.randomUUID(),
                    fingerprint = alice.localIdentityId,
                    linkCode = null,
                ),
            )
            val text = PairingArtifactCodec().encode(artifact)
            val result = bob.coordinator.importPairing(
                PairingBytes(text.toByteArray(Charsets.UTF_8)),
                PairingSource.Camera,
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.Unsupported, (result as PairingResult.Rejected).error.code)
            assertTrue(bob.coordinator.store.listPending().isEmpty())
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun importPairingSelfPairingRejected() {
        val bob = newParty()
        try {
            val created = bob.e2ee.createInvitation()
            val artifact = PairingArtifact.Invitation(
                exchangeId = UUID.randomUUID(),
                mode = PairingMode.IdentityOnly,
                displayName = null,
                e2eeArtifact = created.text(),
                route = null,
            )
            val text = PairingArtifactCodec().encode(artifact)
            val result = bob.coordinator.importPairing(PairingBytes(text.toByteArray(Charsets.UTF_8)), PairingSource.Camera)
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.PairingMismatch, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun importPairingInvalidArtifactRejected() {
        val bob = newParty()
        try {
            val result = bob.coordinator.importPairing(PairingBytes("not an artifact".toByteArray(Charsets.UTF_8)), PairingSource.Camera)
            assertTrue(result is PairingResult.Rejected)
        } finally {
            bob.close()
        }
    }

    // ========================================================================
    // Approve / complete
    // ========================================================================

    @Test
    fun approvePairingResponderCompletesWithExactFingerprint() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            val wrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes

            val bobImport = bob.coordinator.importPairing(wrapper, PairingSource.Camera)
            val bobSession = (bobImport as PairingResult.Ok).session

            val approve = bob.coordinator.approvePairing(
                sessionId = bobSession.id,
                review = bobSession.review!!,
                verification = Verification.InPerson,
                matchedFingerprint = alice.localIdentityId,
                replace = null,
            )
            when (approve) {
                is PairingResult.Ok -> {
                    val paired = approve.session
                    assertEquals(PairingStage.Paired, paired.stage)
                    assertNotNull(paired.relationshipId)
                    assertNotNull(paired.responseText)
                    assertEquals(alice.localIdentityId, paired.expectedPeerIdentityId)
                }
                is PairingResult.Rejected -> error("REJECTED: ${approve.error}")
            }
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun fullTwoPartyPairingEstablishesSameRelationship() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            assertTrue(aliceStart is PairingResult.Ok)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            assertTrue(aliceExport is Admission.Accepted)
            val aliceWrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes

            val bobImport = bob.coordinator.importPairing(aliceWrapper, PairingSource.Camera)
            assertTrue(bobImport is PairingResult.Ok)
            val bobSession = (bobImport as PairingResult.Ok).session
            val bobApprove = bob.coordinator.approvePairing(
                bobSession.id, bobSession.review!!, Verification.InPerson, alice.localIdentityId, null,
            )
            assertTrue("expected Ok but got $bobApprove", bobApprove is PairingResult.Ok)
            val bobPaired = (bobApprove as PairingResult.Ok).session
            assertNotNull(bobPaired.relationshipId)
            assertNotNull(bobPaired.responseText)

            val bobExport = bob.coordinator.exportPairing(bobPaired.id)
            assertTrue(bobExport is Admission.Accepted)
            val bobWrapper = (bobExport as Admission.Accepted<*>).value as PairingBytes

            val aliceImport = alice.coordinator.importPairing(bobWrapper, PairingSource.Paste)
            assertTrue(aliceImport is PairingResult.Ok)
            val aliceResponse = (aliceImport as PairingResult.Ok).session
            assertEquals(PairingStage.Response, aliceResponse.stage)
            assertEquals(aliceSession.exchangeId, aliceResponse.exchangeId)

            val aliceComplete = alice.coordinator.approvePairing(
                aliceResponse.id, aliceResponse.review!!, Verification.InPerson, bob.localIdentityId, null,
            )
            assertTrue(aliceComplete is PairingResult.Ok)
            val alicePaired = (aliceComplete as PairingResult.Ok).session
            assertEquals(PairingStage.Paired, alicePaired.stage)
            assertEquals(bobPaired.relationshipId, alicePaired.relationshipId)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun approvePairingWrongFingerprintRejected() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            val wrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes
            val bobImport = bob.coordinator.importPairing(wrapper, PairingSource.Camera)
            val bobSession = (bobImport as PairingResult.Ok).session

            val approve = bob.coordinator.approvePairing(
                bobSession.id, bobSession.review!!, Verification.InPerson, "00".repeat(16), null,
            )
            assertTrue(approve is PairingResult.Rejected)
            assertEquals(ErrorCode.VerificationRequired, (approve as PairingResult.Rejected).error.code)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun approvePairingExpiredSessionRejected() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            val wrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes

            val bobSession = (bob.coordinator.importPairing(wrapper, PairingSource.Camera) as PairingResult.Ok).session
            // Force expiry against the controllable clock.
            val expired = bobSession.copy(expiresAt = java.time.Instant.ofEpochMilli(bob.clock.nowMillis - 10_000L))
            bob.coordinator.store.save(expired)

            bob.clock.nowMillis = bob.clock.nowMillis + 20L * 60 * 1000
            val approve = bob.coordinator.approvePairing(
                expired.id, expired.review!!, Verification.InPerson, alice.localIdentityId, null,
            )
            assertTrue(approve is PairingResult.Rejected)
            assertEquals(ErrorCode.Expired, (approve as PairingResult.Rejected).error.code)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun declinePairingCancelsLocally() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            val wrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes

            val bobImport = bob.coordinator.importPairing(wrapper, PairingSource.Camera)
            val bobSession = (bobImport as PairingResult.Ok).session
            bob.coordinator.declinePairing(bobSession.id)
            val stored = bob.coordinator.session(bobSession.id)!!
            assertEquals(PairingStage.Cancelled, stored.stage)
            assertNotNull(stored.error)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun cancelPairingCancelsLocally() {
        val alice = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (aliceStart as PairingResult.Ok).session
            alice.coordinator.cancelPairing(session.id)
            val stored = alice.coordinator.session(session.id)!!
            assertEquals(PairingStage.Cancelled, stored.stage)
            assertNotNull(stored.error)
        } finally {
            alice.close()
        }
    }

    @Test
    fun discardPendingRevokesNewRelationship() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            val wrapper = (aliceExport as Admission.Accepted<*>).value as PairingBytes
            val bobImport = bob.coordinator.importPairing(wrapper, PairingSource.Camera)
            val bobSession = (bobImport as PairingResult.Ok).session
            val bobApprove = bob.coordinator.approvePairing(
                bobSession.id, bobSession.review!!, Verification.InPerson, alice.localIdentityId, null,
            )
            val relationshipId = (bobApprove as PairingResult.Ok).session.relationshipId!!
            assertEquals(RelationshipOwnership.Owned, bob.coordinator.session(bobSession.id)!!.relationshipOwnership)
            assertTrue(bob.e2ee.relationships().any { it.relationshipId == relationshipId && it.state == RelationshipState.ACTIVE })
            bob.coordinator.discardPending(bobSession.id)
            val stored = bob.coordinator.session(bobSession.id)!!
            assertEquals(PairingStage.Cancelled, stored.stage)
            assertNull(stored.relationshipId)
            // Relationship was revoked locally.
            assertTrue(
                bob.e2ee.relationships().any {
                    it.relationshipId == relationshipId && it.state == RelationshipState.REVOKED
                },
            )
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun discardBorrowedOrAmbiguousRelationshipPreservesActualTrust() {
        val alice = newParty()
        val bob = newParty()
        try {
            val start = (alice.coordinator.startPairing(PairingMode.Combined, null) as PairingResult.Ok).session
            val wrapper = (alice.coordinator.exportPairing(start.id) as Admission.Accepted<*>).value as PairingBytes
            val review = (bob.coordinator.importPairing(wrapper, PairingSource.Camera) as PairingResult.Ok).session
            val paired = (bob.coordinator.approvePairing(
                review.id, review.review!!, Verification.InPerson, alice.localIdentityId, null,
            ) as PairingResult.Ok).session
            val relationshipId = paired.relationshipId!!
            verifiedContact(bob.chatStore, "contact-1", alice.localIdentityId, relationshipId.toHex())

            for (ownership in RelationshipOwnership.values()) {
                val repair = (bob.coordinator.repairRoute(
                    "contact-1", "https://chat.example", "11111111-1111-1111-1111-111111111111",
                    alice.localIdentityId, alice.localIdentityId,
                ) as PairingResult.Ok).session
                assertEquals(RelationshipOwnership.Borrowed, bob.coordinator.session(repair.id)!!.relationshipOwnership)
                // Even inconsistent ownership must never authorize route-only revocation.
                bob.coordinator.store.save(repair.copy(relationshipOwnership = ownership))
                bob.coordinator.discardPending(repair.id)
                assertEquals(PairingStage.Cancelled, bob.coordinator.session(repair.id)!!.stage)
                assertTrue(bob.e2ee.relationships().any {
                    it.relationshipId == relationshipId && it.state == RelationshipState.ACTIVE
                })
            }

            // Legacy or ambiguous ownership on a non-repair session is also non-revocable.
            bob.coordinator.store.save(paired.copy(relationshipOwnership = RelationshipOwnership.Unknown))
            bob.coordinator.discardPending(paired.id)
            assertTrue(bob.e2ee.relationships().any {
                it.relationshipId == relationshipId && it.state == RelationshipState.ACTIVE
            })
        } finally {
            alice.close(); bob.close()
        }
    }

    // ========================================================================
    // Route operations and stale-generation rejection
    // ========================================================================

    @Test
    fun retryPairingRouteMatchingGenerationSucceeds() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (start as PairingResult.Ok).session.copy(routeGeneration = 7L, contactUpdatedAtMs = 1_000L)
            alice.coordinator.store.save(session)
            val result = alice.coordinator.retryPairingRoute(session.id, 7L, 1_000L)
            assertTrue(result is PairingResult.Ok)
            assertEquals(Route.Pending, (result as PairingResult.Ok).session.route)
        } finally {
            alice.close()
        }
    }

    @Test
    fun retryPairingRouteStaleRouteGenerationRejected() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (start as PairingResult.Ok).session.copy(routeGeneration = 7L, contactUpdatedAtMs = 1_000L)
            alice.coordinator.store.save(session)
            val result = alice.coordinator.retryPairingRoute(session.id, 8L, 1_000L)
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.RouteUnavailable, (result as PairingResult.Rejected).error.code)
            assertEquals(NextAction.RestoreRoute, (result as PairingResult.Rejected).error.nextAction)
        } finally {
            alice.close()
        }
    }

    @Test
    fun retryPairingRouteStaleContactGenerationRejected() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (start as PairingResult.Ok).session.copy(routeGeneration = 7L, contactUpdatedAtMs = 1_000L)
            alice.coordinator.store.save(session)
            val result = alice.coordinator.retryPairingRoute(session.id, 7L, 2_000L)
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.RouteUnavailable, (result as PairingResult.Rejected).error.code)
        } finally {
            alice.close()
        }
    }

    @Test
    fun retryPairingRouteOnlyFailsClosed() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (start as PairingResult.Ok).session.copy(mode = PairingMode.RouteOnly)
            alice.coordinator.store.save(session)

            val result = alice.coordinator.retryPairingRoute(session.id, 0L, 0L)

            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.Unsupported, (result as PairingResult.Rejected).error.code)
            assertEquals(Route.Missing, alice.coordinator.session(session.id)!!.route)
        } finally {
            alice.close()
        }
    }

    // ========================================================================
    // Route-only repair (boundary behavior: no new trust, origin/fingerprint bound)
    // ========================================================================

    private fun verifiedContact(chatStore: ChatStore, id: String, fingerprint: String, relationshipId: String? = null, trust: StorageTrust = StorageTrust.Verified) {
        chatStore.installationDao().insertContact(
            ContactEntity(
                id = id,
                identityId = fingerprint,
                activeIdentityId = fingerprint,
                relationshipId = relationshipId,
                conversationId = "conversation-$id",
                peerName = null,
                sharedNameRevision = 0,
                nickname = null,
                avatarRef = null,
                trust = trust,
                blocked = false,
                muted = false,
                pairingState = PairingState.None,
                createdAtMs = 1_000_000_000_000L,
                updatedAtMs = 1_000_000_000_000L,
                retiredAtMs = null,
            )
        )
    }

    // ========================================================================
    // Route-only repair (exact binding, retains existing relationship, no new trust)
    // ========================================================================

    @Test
    fun repairRouteValidOfferCreatesReviewSessionAndRetainsRelationship() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "aa".repeat(32),
            )
            assertTrue(result is PairingResult.Ok)
            val session = (result as PairingResult.Ok).session
            assertEquals(PairingMode.RouteOnly, session.mode)
            assertEquals(PairingStage.Review, session.stage)
            assertEquals(Route.Pending, session.route)
            assertEquals("aa".repeat(32), session.expectedPeerIdentityId)
            assertEquals("https://chat.example", session.origin)
            assertEquals("11111111-1111-1111-1111-111111111111", session.offeredEndpoint)
            assertEquals("aa".repeat(32), session.offeredFingerprint)
            assertNotNull(session.relationshipId)
            // Route-only retains the existing relationship; no E2EE invitation is created.
            assertNull(session.invitationText)
            val approval = bob.coordinator.approvePairing(
                session.id, session.review!!, Verification.InPerson, session.fingerprint, null,
            )
            assertTrue(approval is PairingResult.Rejected)
            assertEquals(ErrorCode.Unsupported, (approval as PairingResult.Rejected).error.code)
            val stored = bob.coordinator.session(session.id)!!
            assertEquals(PairingStage.Review, stored.stage)
            assertEquals(Route.Pending, stored.route)
            assertEquals(session.relationshipId, stored.relationshipId)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteWrongOriginRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://evil.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "aa".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.WrongOrigin, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteFingerprintMismatchRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "bb".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.PairingMismatch, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteOfferedFingerprintNotPinnedRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "cc".repeat(32),
                expectedPeerFingerprint = "cc".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.PairingMismatch, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteSelfRouteRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", bob.localIdentityId, "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = bob.localIdentityId,
                expectedPeerFingerprint = bob.localIdentityId,
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.PairingMismatch, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteUnknownContactRejected() {
        val bob = newParty()
        try {
            val result = bob.coordinator.repairRoute(
                contactId = "unknown",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "aa".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.Invalid, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteUnverifiedContactRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), null, trust = StorageTrust.Unverified)
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "11111111-1111-1111-1111-111111111111",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "aa".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.ReplacementRequired, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    @Test
    fun repairRouteNonCanonicalEndpointRejected() {
        val bob = newParty()
        try {
            verifiedContact(bob.chatStore, "contact-1", "aa".repeat(32), "bb".repeat(32))
            val result = bob.coordinator.repairRoute(
                contactId = "contact-1",
                offeredOrigin = "https://chat.example",
                offeredEndpoint = "{11111111-1111-1111-1111-111111111111}",
                offeredFingerprint = "aa".repeat(32),
                expectedPeerFingerprint = "aa".repeat(32),
            )
            assertTrue(result is PairingResult.Rejected)
            assertEquals(ErrorCode.Invalid, (result as PairingResult.Rejected).error.code)
        } finally {
            bob.close()
        }
    }

    // ========================================================================
    // Recovery
    // ========================================================================

    @Test
    fun recoverPendingReturnsValidPendingSession() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.IdentityOnly, null)
            val session = (start as PairingResult.Ok).session
            val recovered = alice.coordinator.recoverPending().sessions
            assertEquals(1, recovered.size)
            assertEquals(session.id, recovered.first().id)
        } finally {
            alice.close()
        }
    }

    @Test
    fun recoverPendingMarksExpiredSessionTerminal() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.IdentityOnly, null)
            val session = (start as PairingResult.Ok).session
            // Force expiry against the controllable clock.
            val expired = session.copy(expiresAt = java.time.Instant.ofEpochMilli(alice.clock.nowMillis - 10_000L))
            alice.coordinator.store.save(expired)
            val recovered = alice.coordinator.recoverPending().sessions
            assertTrue(recovered.isEmpty())
            val stored = alice.coordinator.session(session.id)!!
            assertEquals(PairingStage.Expired, stored.stage)
            assertNotNull(stored.error)
        } finally {
            alice.close()
        }
    }

    @Test
    fun keepIdentityOnlyTransitionsStage() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.IdentityOnly, null)
            val session = (start as PairingResult.Ok).session
            alice.coordinator.keepIdentityOnly(session.id)
            val stored = alice.coordinator.session(session.id)!!
            assertEquals(PairingStage.IdentityOnly, stored.stage)
        } finally {
            alice.close()
        }
    }

    // ========================================================================
    // Error shape
    // ========================================================================

    @Test
    fun chatErrorHasExpectedShape() {
        val error = ChatError(ErrorCode.WrongOrigin, false, NextAction.Review)
        assertEquals(ErrorCode.WrongOrigin, error.code)
        assertFalse(error.retryable)
        assertEquals(NextAction.Review, error.nextAction)
    }

    // ========================================================================
    // Route completion (retryPairingRoute)
    // ========================================================================

    @Test
    fun retryPairingRouteDoesNotActivateFromLocalRouteRecord() {
        val alice = newParty()
        try {
            val peerFingerprint = "aa".repeat(32)
            verifiedContact(alice.chatStore, "contact-1", peerFingerprint, "rr".repeat(32))
            alice.chatStore.transportDao().insertRoute(RouteEntity(
                id = "route-1", linkId = "link-1", contactId = "contact-1", serverId = 1,
                localEndpoint = "local", remoteEndpoint = "remote",
                status = RouteState.Active, generation = 0L, activeKey = "key-1",
                createdAtMs = 1L, updatedAtMs = 1L, retiredAtMs = null,
            ))
            val start = alice.coordinator.startPairing(PairingMode.Combined, null)
            val session = (start as PairingResult.Ok).session.copy(
                expectedPeerIdentityId = peerFingerprint, routeGeneration = 0L, contactUpdatedAtMs = 0L,
            )
            alice.coordinator.store.save(session)
            val result = alice.coordinator.retryPairingRoute(session.id, 0L, 0L)
            assertTrue(result is PairingResult.Ok)
            assertEquals(Route.Pending, (result as PairingResult.Ok).session.route)
            val stored = alice.coordinator.session(session.id)!!
            assertEquals(Route.Pending, stored.route)
            assertEquals(session.stage, stored.stage)
            assertEquals(session.relationshipId, stored.relationshipId)
        } finally {
            alice.close()
        }
    }

    // ========================================================================
    // Approval rebind and atomic trust/session persistence
    // ========================================================================

    @Test
    fun approvePairingRebindsExactWrapperFields() {
        val alice = newParty()
        val bob = newParty()
        try {
            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            assertTrue(aliceExport is Admission.Accepted)
            val aliceInviteText = String(((aliceExport as Admission.Accepted<*>).value as PairingBytes).copyBytes(), Charsets.UTF_8)
            val bobImport = bob.coordinator.importPairing(
                PairingBytes(aliceInviteText.toByteArray(Charsets.UTF_8)), PairingSource.Camera,
            )
            val bobSession = (bobImport as PairingResult.Ok).session
            // Drift the bound wrapper endpoint after import: rebind must reject.
            val drifted = bobSession.copy(wrapperText = PairingArtifactCodec().encode(
                PairingArtifact.Invitation(
                    exchangeId = bobSession.exchangeId,
                    mode = PairingMode.Combined,
                    displayName = null,
                    e2eeArtifact = bobSession.invitationText!!,
                    route = RouteSection(
                        origin = "https://chat.example",
                        endpoint = UUID.randomUUID(),
                        fingerprint = alice.localIdentityId,
                        linkCode = null,
                    ),
                )
            ))
            bob.coordinator.store.save(drifted)
            val approve = bob.coordinator.approvePairing(
                bobSession.id, bobSession.review!!, Verification.InPerson, bobSession.fingerprint, null,
            )
            assertTrue(approve is PairingResult.Rejected)
            assertEquals(ErrorCode.PairingMismatch, (approve as PairingResult.Rejected).error.code)
        } finally {
            alice.close(); bob.close()
        }
    }

    @Test
    fun approvePairingSaveFailureRollsBackNewlyCreatedTrust() {
        val alice = newParty()
        val bobStorage = StorageTestFixture()
        val bobChatStore = bobStorage.open()
        try {
            val store = ChatE2eeSecurityStore(bobChatStore)
            val protector = FailingKeyProtector()
            val bobE2ee = ChatE2ee(
                store = store, protector = protector, context = ApplicationContext.of(APPLICATION_CONTEXT),
                config = E2eeConfig.defaults(), clock = E2eeClock.system(),
            )
            bobE2ee.initializeIdentity()
            val clock = FakePairingClock(System.currentTimeMillis())
            val bobCoordinator = PairingCoordinator(bobChatStore, bobE2ee, protector, clock, "https://chat.example")

            val aliceStart = alice.coordinator.startPairing(PairingMode.Combined, null)
            val aliceSession = (aliceStart as PairingResult.Ok).session
            val aliceExport = alice.coordinator.exportPairing(aliceSession.id)
            assertTrue(aliceExport is Admission.Accepted)
            val aliceResponseText = String(((aliceExport as Admission.Accepted<*>).value as PairingBytes).copyBytes(), Charsets.UTF_8)
            val bobImport = bobCoordinator.importPairing(
                PairingBytes(aliceResponseText.toByteArray(Charsets.UTF_8)), PairingSource.Camera,
            )
            val bobSession = (bobImport as PairingResult.Ok).session

            // Session persistence fails after identity setup: newly created trust must be rolled back.
            protector.failWrap = true
            val approve = bobCoordinator.approvePairing(
                bobSession.id, bobSession.review!!, Verification.InPerson, bobSession.fingerprint, null,
            )
            assertTrue(approve is PairingResult.Rejected)
            assertEquals(ErrorCode.KeyUnavailable, (approve as PairingResult.Rejected).error.code)
            // No ACTIVE relationship survives a failed session save.
            assertFalse(bobE2ee.relationships().any { it.state == RelationshipState.ACTIVE })
        } finally {
            alice.close()
            bobStorage.close()
        }
    }

    // ========================================================================
    // Recovery: transient failures are not expiry
    // ========================================================================

    @Test
    fun recoverPendingTransientFailureDoesNotExpireSession() {
        val fixture = StorageTestFixture()
        val chatStore = fixture.open()
        try {
            val store = ChatE2eeSecurityStore(chatStore)
            val protector = TestKeyProtector()
            val e2ee = ChatE2ee(
                store = store, protector = protector, context = ApplicationContext.of(APPLICATION_CONTEXT),
                config = E2eeConfig.defaults(), clock = E2eeClock.system(),
            )
            e2ee.initializeIdentity()
            val clock = FakePairingClock(System.currentTimeMillis())
            val coordinator = PairingCoordinator(chatStore, e2ee, protector, clock, "https://chat.example")

            val session = PairingSession(
                id = SessionId(UUID.randomUUID()), mode = PairingMode.IdentityOnly, role = PairingRole.Initiator,
                stage = PairingStage.Review, expiresAt = null, fingerprint = "fp", source = null,
                review = ReviewHandle(UUID.randomUUID()), route = Route.Missing, remoteCompletionKnown = false,
                displayHint = null, error = null, exchangeId = UUID.randomUUID(), invitationId = null,
                invitationText = "e2ee1:invitation:deadbeef", responseText = null,
                localIdentityId = "fp", expectedPeerIdentityId = "aa".repeat(32),
                origin = "https://chat.example", routeGeneration = null, contactUpdatedAtMs = null,
                linkId = null, linkOfferCode = null, linkOfferExpiresAt = null,
                relationshipId = null, replacing = false, createdAtMs = clock.nowMillis,
            )
            coordinator.store.save(session)

            val throwingStore = ThrowingSecurityStore(store)
            val throwingE2ee = ChatE2ee(
                store = throwingStore, protector = protector, context = ApplicationContext.of(APPLICATION_CONTEXT),
                config = E2eeConfig.defaults(), clock = E2eeClock.system(),
            )
            val recovering = PairingCoordinator(chatStore, throwingE2ee, protector, clock, "https://chat.example")

            val recovered = recovering.recoverPending()
            assertTrue(recovered.sessions.isEmpty())
            assertEquals(listOf(session.id), recovered.deferred)
            val stored = recovering.store.load(session.id)!!
            assertEquals(PairingStage.Review, stored.stage)
        } finally {
            fixture.close()
        }
    }

    // ========================================================================
    // Key protector failures must not escape store load/list/recovery
    // ========================================================================

    @Test
    fun keyProtectorUnwrapFailureDoesNotEscapeStore() {
        val alice = newParty()
        try {
            val start = alice.coordinator.startPairing(PairingMode.IdentityOnly, null)
            val session = (start as PairingResult.Ok).session
            val failingProtector = object : KeyProtector {
                override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
                    throw KeyUnavailableException(true, "fail")
                override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray =
                    throw KeyUnavailableException(true, "fail")
            }
            val failingStore = ChatStorePairingSessionStore(alice.chatStore, failingProtector)
            val failure = assertThrows(PairingSessionUnreadableException::class.java) { failingStore.load(session.id) }
            assertEquals(UnreadableSession.KeyRejected, failure.reason)
            val scan = failingStore.scan()
            assertTrue(scan.sessions.isEmpty())
            assertEquals(listOf(session.id), scan.unreadable.map { it.sessionId })
        } finally {
            alice.close()
        }
    }

    private class FailingKeyProtector : KeyProtector {
        private val delegate = TestKeyProtector()
        var failWrap = false
        override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            if (failWrap) throw KeyUnavailableException(false, "wrap failed")
            return delegate.wrap(plaintext, associatedData)
        }
        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray =
            delegate.unwrap(wrapped, associatedData)
    }

    private class ThrowingSecurityStore(private val delegate: SecurityStore) : SecurityStore {
        override fun <T> inTransaction(body: TransactionBody<T>): T =
            throw StoreException(StoreException.Kind.UNAVAILABLE, "transient")
    }
}
