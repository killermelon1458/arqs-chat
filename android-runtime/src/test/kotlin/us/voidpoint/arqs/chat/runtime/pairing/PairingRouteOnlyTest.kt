package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.store.RelationshipState
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import java.util.UUID

/** Authenticated route-only repair (plan step 10), with the review gate enabled for tests only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingRouteOnlyTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay, routeOnly = true)
    private val bob = TestParty(relay = relay, routeOnly = true)
    private val aliceContact = UUID.randomUUID().toString()
    private val bobContact = UUID.randomUUID().toString()
    private lateinit var relationship: RelationshipId

    @Before
    fun establishTrust() {
        val start = alice.start(PairingMode.IdentityOnly)
        val bobPaired = bob.approve(bob.import(alice.export(start)), alice)
        val alicePaired = alice.approve(alice.import(bob.export(bobPaired)), bob)
        relationship = bobPaired.relationshipId!!
        publish(alice, aliceContact, bob, alicePaired.relationshipId!!)
        publish(bob, bobContact, alice, relationship)
    }

    @After fun tearDown() { alice.close(); bob.close() }

    private fun publish(party: TestParty, id: String, peer: TestParty, relationshipId: RelationshipId) {
        party.chatStore.installationDao().insertContact(ContactEntity(
            id = id, identityId = peer.identity, activeIdentityId = peer.identity,
            relationshipId = relationshipId.toHex(), conversationId = "conversation-$id", peerName = null,
            sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified, blocked = false,
            muted = false, pairingState = PairingState.Paired, createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
        ))
    }

    private fun change(party: TestParty, id: String, edit: (ContactEntity) -> ContactEntity) {
        party.chatStore.installationDao().updateContact(edit(party.chatStore.installationDao().contact(id)!!))
    }

    private fun offer(): PairingSession {
        val start = alice.coordinator.startPairing(PairingMode.RouteOnly, aliceContact).ok()
        return runBlocking { alice.coordinator.prepareRouteOffer(start.id) }.ok()
    }

    private fun approve(
        party: TestParty, session: PairingSession, peer: TestParty,
        verification: Verification = Verification.IndependentFingerprint,
    ) = party.coordinator.approvePairing(session.id, session.review!!, verification, peer.identity, null)

    private fun importCode(party: TestParty, text: String) =
        party.coordinator.importPairing(pairingBytes(text), PairingSource.Paste).rejected().code

    private fun assertTrustUntouched() {
        for (party in listOf(alice, bob)) {
            val only = party.e2ee.relationships().single()
            assertEquals(relationship, only.relationshipId)
            assertEquals(RelationshipState.ACTIVE, only.state)
        }
    }

    @Test
    fun exactOfferAndResponseRepairBothRoutesWithoutNewTrust() {
        val offered = offer()
        val wire = PairingArtifactCodec().decode(pairingText(alice.export(offered)))
        assertNull(wire.e2eeArtifact)
        assertEquals(bob.identity, wire.route!!.peerFingerprint)

        val review = bob.import(alice.export(offered))
        assertEquals(PairingStage.Review, review.stage)
        assertTrue("no response before approval", bob.coordinator.exportPairing(review.id) is Admission.Rejected)
        assertTrue("no redemption before approval", bob.routeResult(review) is PairingResult.Rejected)
        assertEquals(0, bob.transport!!.redeemCalls)

        val bobApproved = approve(bob, review, alice).ok()
        assertEquals(Route.Active, bob.routeResult(bobApproved).ok().route)
        val response = alice.import(bob.export(bobApproved))
        assertEquals(PairingStage.Response, response.stage)
        val aliceApproved = approve(alice, response, bob).ok()
        assertEquals(Route.Active, alice.routeResult(aliceApproved).ok().route)

        val link = relay.links.single()
        for ((party, contact) in listOf(alice to aliceContact, bob to bobContact)) {
            assertNull("no server row is published in this test", party.chatStore.transportDao().activeRoute(contact))
        }
        assertEquals(link.id.toString(), alice.session(offered).linkId)
        assertTrustUntouched()
    }

    @Test
    fun forwardedOfferNeedsAnAuthenticatedChannel() {
        val wrapper = alice.export(offer())
        val pasted = bob.import(wrapper, PairingSource.Paste)
        assertEquals(
            ErrorCode.VerificationRequired, approve(bob, pasted, alice, Verification.InPerson).rejected().code,
        )
        bob.coordinator.declinePairing(pasted.id)
        val scanned = bob.import(wrapper, PairingSource.Camera)
        assertTrue(approve(bob, scanned, alice, Verification.InPerson) is PairingResult.Ok)
    }

    @Test
    fun unsolicitedSelfMisaddressedAndWrongOriginArtifactsAreRejected() {
        val offered = offer()
        val invitation = PairingArtifactCodec().decode(pairingText(alice.export(offered))) as PairingArtifact.Invitation
        val route = invitation.route!!
        fun encode(changed: RouteSection) = PairingArtifactCodec().encode(invitation.copy(route = changed))

        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(peerFingerprint = "aa".repeat(32)))))
        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(peerFingerprint = null))))
        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(fingerprint = "cc".repeat(32)))))
        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(fingerprint = bob.identity))))
        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(endpoint = bob.transport!!.endpoint))))
        assertEquals(ErrorCode.PairingMismatch, importCode(bob, encode(route.copy(linkCode = null))))
        assertEquals(ErrorCode.WrongOrigin, importCode(bob, encode(route.copy(origin = "https://evil.example"))))
        assertEquals("own offer", ErrorCode.PairingMismatch, importCode(alice, pairingText(alice.export(offered))))

        val unsolicited = PairingArtifact.Response(
            UUID.randomUUID(), null, PairingMode.RouteOnly, null, null,
            RouteSection(TEST_ORIGIN, bob.transport.endpoint, bob.identity, null, alice.identity),
        )
        val id = unsolicited.exchangeId
        assertEquals(
            ErrorCode.PairingMismatch,
            importCode(alice, PairingArtifactCodec().encode(unsolicited.copy(reference = id))),
        )
        assertTrustUntouched()
    }

    @Test
    fun alteredOfferBytesFailAtApproval() {
        val review = bob.import(alice.export(offer()))
        val parsed = PairingArtifactCodec().decode(review.wrapperText!!) as PairingArtifact.Invitation
        for (changed in listOf(
            review.copy(wrapperText = PairingArtifactCodec().encode(
                parsed.copy(route = parsed.route!!.copy(endpoint = UUID.randomUUID())))),
            review.copy(wrapperText = PairingArtifactCodec().encode(
                parsed.copy(route = parsed.route!!.copy(peerFingerprint = alice.identity)))),
            review.copy(linkOfferCode = "OTHER"),
            review.copy(wrapperText = null),
        )) {
            bob.coordinator.store.save(changed)
            assertEquals(ErrorCode.PairingMismatch, approve(bob, changed, alice).rejected().code)
        }
    }

    @Test
    fun contactChangeBlockRevocationAndExpiryStopTheRepair() {
        val review = bob.import(alice.export(offer()))

        change(bob, bobContact) { it.copy(updatedAtMs = 2) }
        assertEquals(ErrorCode.RouteUnavailable, approve(bob, review, alice).rejected().code)
        change(bob, bobContact) { it.copy(updatedAtMs = 1, blocked = true) }
        assertEquals(ErrorCode.Blocked, approve(bob, review, alice).rejected().code)
        change(bob, bobContact) { it.copy(blocked = false, trust = Trust.ReplacementRequired) }
        assertEquals(ErrorCode.ReplacementRequired, approve(bob, review, alice).rejected().code)
        change(bob, bobContact) { it.copy(trust = Trust.Verified) }

        bob.clock.nowMillis += 600_000
        assertEquals(ErrorCode.Expired, approve(bob, review, alice).rejected().code)
        bob.clock.nowMillis -= 600_000

        bob.e2ee.revokeRelationship(relationship)
        assertEquals(ErrorCode.ReplacementRequired, approve(bob, review, alice).rejected().code)
        assertEquals(0, bob.transport!!.redeemCalls)
        assertEquals(
            ErrorCode.ReplacementRequired,
            bob.coordinator.startPairing(PairingMode.RouteOnly, bobContact).rejected().code,
        )
    }

    @Test
    fun replacementCannotBeSmuggledThroughRepair() {
        val review = bob.import(alice.export(offer()))
        val result = bob.coordinator.approvePairing(
            review.id, review.review!!, Verification.IndependentFingerprint, alice.identity,
            ContactId(UUID.fromString(bobContact)),
        )
        assertEquals(ErrorCode.PairingMismatch, result.rejected().code)
        assertTrustUntouched()
    }

    @Test
    fun codecKeepsRouteOnlyAndTrustArtifactsApart() {
        val codec = PairingArtifactCodec()
        val offered = codec.decode(pairingText(alice.export(offer()))) as PairingArtifact.Invitation
        for (bad in listOf(
            offered.copy(e2eeArtifact = "e2ee1:x"),
            offered.copy(route = null),
            offered.copy(mode = PairingMode.Combined),
        )) {
            assertEquals(ErrorCode.Invalid, importCode(bob, codec.encode(bad)))
        }
    }

    @Test
    fun gateIsOffByDefault() {
        val wrapper = alice.export(offer())
        TestParty(relay = relay).use { carol ->
            assertEquals(
                ErrorCode.Unsupported,
                carol.coordinator.importPairing(wrapper, PairingSource.Camera).rejected().code,
            )
            assertEquals(
                ErrorCode.Unsupported,
                carol.coordinator.startPairing(PairingMode.RouteOnly, aliceContact).rejected().code,
            )
        }
        assertFalse(relay.links.isNotEmpty())
    }

    private fun publishServer(party: TestParty) = party.chatStore.transportDao().insertServer(ServerEntity(
        origin = TEST_ORIGIN, enrollmentMode = ServerEnrollmentMode.Public, enrollmentState = ServerState.Active,
        credentialRef = "ref", nodeEndpoint = null, defaultEndpoint = null, activeKey = TEST_ORIGIN,
        createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
    ))

    /** One complete repair; returns bob's and alice's active route rows. */
    private fun repair(): Pair<RouteEntity, RouteEntity> {
        val bobApproved = approve(bob, bob.import(alice.export(offer())), alice).ok()
        bob.routeResult(bobApproved).ok()
        val aliceApproved = approve(alice, alice.import(bob.export(bobApproved)), bob).ok()
        assertEquals(Route.Active, alice.routeResult(aliceApproved).ok().route)
        return bob.chatStore.transportDao().activeRoute(bobContact)!! to
            alice.chatStore.transportDao().activeRoute(aliceContact)!!
    }

    private fun retire(party: TestParty, row: RouteEntity) =
        party.chatStore.transportDao().retireRoute(row.id, 2, 2)

    @Test
    fun trustedChannelApprovesAPastedOfferWithoutComparison() {
        val pasted = bob.import(alice.export(offer()), PairingSource.Paste)
        val approved = bob.coordinator.approvePairing(
            pasted.id, pasted.review!!, TrustMethod.TrustedChannel, null, null,
        ).ok()
        assertEquals(TrustMethod.TrustedChannel, bob.session(approved).trustMethod)
        assertEquals(Route.Active, bob.routeResult(approved).ok().route)
        assertTrustUntouched()
    }

    @Test
    fun routeTamperingIsRejectedUnderEveryMethod() {
        val scanned = bob.import(alice.export(offer()), PairingSource.Camera)
        bob.coordinator.store.save(scanned.copy(offeredEndpoint = UUID.randomUUID().toString()))
        for (method in TrustMethod.entries) {
            val result = bob.coordinator.approvePairing(scanned.id, scanned.review!!, method, alice.identity, null)
            assertEquals(method.name, ErrorCode.PairingMismatch, result.rejected().code)
        }
        assertEquals(0, bob.transport!!.redeemCalls)
    }

    @Test
    fun generationContinuesAfterARetiredRouteAndTheOldLinkIsNotAdopted() {
        publishServer(alice)
        publishServer(bob)
        val (bobFirst, aliceFirst) = repair()
        assertEquals(0L, bobFirst.generation)
        retire(bob, bobFirst)
        retire(alice, aliceFirst)
        assertEquals("revocation is still outstanding", 1, relay.links.size)

        val (bobSecond, aliceSecond) = repair()
        assertEquals(1L, bobSecond.generation)
        assertEquals(1L, aliceSecond.generation)
        assertTrue(bobSecond.linkId != bobFirst.linkId)
        assertEquals(bobSecond.linkId, aliceSecond.linkId)
        assertTrustUntouched()
    }

    @Test
    fun aRouteThatCameAndWentMakesAnEarlierRepairStale() {
        val review = bob.import(alice.export(offer()), PairingSource.Camera)
        publishServer(bob)
        val row = RouteEntity(
            id = "row", linkId = UUID.randomUUID().toString(), contactId = bobContact,
            serverId = bob.chatStore.transportDao().activeServer()!!.id, localEndpoint = "a", remoteEndpoint = "b",
            status = RouteState.Active, generation = 0, activeKey = bobContact, createdAtMs = 1, updatedAtMs = 1,
            retiredAtMs = null,
        )
        bob.chatStore.transportDao().insertRoute(row)
        retire(bob, row)
        assertEquals(ErrorCode.RouteUnavailable, approve(bob, review, alice).rejected().code)
    }
}
