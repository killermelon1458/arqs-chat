package us.voidpoint.arqs.chat.runtime.contacts

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleEngine
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.acceptance.InboundAcceptor
import us.voidpoint.arqs.chat.runtime.lifecycle.E2eeTrustRevoker
import us.voidpoint.arqs.chat.runtime.lifecycle.PairingRouteSessions
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.pairing.FakeRelay
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.PublicationResult
import us.voidpoint.arqs.chat.runtime.pairing.TEST_ORIGIN
import us.voidpoint.arqs.chat.runtime.pairing.TestParty
import us.voidpoint.arqs.chat.runtime.pairing.ok
import us.voidpoint.arqs.chat.runtime.pairing.rejected
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.MonotonicTime
import us.voidpoint.arqs.e2ee.store.RelationshipState

/** Contact publication, its recovery after process death, and unpublished trust (PAIR-R3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ContactPublicationTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)

    @After fun tearDown() { alice.close(); bob.close() }

    /** A clock both sides' engines and coordinators can be moved on together. */
    private class LaterClock : E2eeClock {
        var laterMs = 0L
        override fun isWallClockReliable() = true
        override fun wallMillis() = System.currentTimeMillis() + laterMs
        override fun monotonic() = MonotonicTime("test", System.nanoTime() + laterMs * 1_000_000)
    }

    /** Lets the approval record its decision, then fails the save that follows the engine's commit. */
    private fun dieAfterCommit(party: TestParty, approve: () -> PairingResult) {
        val database = party.chatStore.supportDatabase()
        database.execSQL("CREATE TABLE saves (n INTEGER)")
        database.execSQL("INSERT INTO saves VALUES (0)")
        database.execSQL(
            "CREATE TRIGGER die BEFORE INSERT ON pairing_session BEGIN UPDATE saves SET n = n + 1; " +
                "SELECT CASE WHEN (SELECT n FROM saves) > 1 THEN RAISE(ABORT, 'x') END; END",
        )
        assertTrue(approve() is PairingResult.Rejected)
        database.execSQL("DROP TRIGGER die")
        database.execSQL("DROP TABLE saves")
    }

    @Test fun anApprovalCutShortIsFinishedAfterItsInvitationExpired() {
        for (responder in listOf(true, false)) {
            val time = LaterClock()
            TestParty(e2eeClock = time).use { a ->
                TestParty(e2eeClock = time).use { b ->
                    val invitation = a.start(PairingMode.IdentityOnly)
                    val review = b.import(a.export(invitation))
                    val party: TestParty
                    if (responder) {
                        party = b
                        dieAfterCommit(b) { b.approveResult(review, a) }
                    } else {
                        party = a
                        a.import(b.export(b.approve(review, a)))
                        dieAfterCommit(a) { a.approveResult(a.session(invitation), b) }
                    }
                    assertEquals(1, states(party).size)
                    assertTrue(contacts(party).isEmpty())

                    time.laterMs = 24L * 3600 * 1000
                    party.clock.nowMillis += time.laterMs
                    party.restart()
                    party.coordinator.publishRecovered()

                    assertEquals("responder=$responder", 1, contacts(party).size)
                    assertTrue(unpublished(party).isEmpty())
                }
            }
        }
    }

    @Test fun anApprovalCutShortIsNotOfferedForFinishingAtAnotherServer() {
        val relay = FakeRelay()
        TestParty(relay = relay).use { a ->
            TestParty(relay = relay).use { b ->
                val invitation = a.startRouted()
                val review = b.import(a.export(invitation))
                dieAfterCommit(b) { b.approveResult(review, a) }
                assertTrue(unpublished(b).single().resumable.isNotEmpty())

                b.origin = "https://other.example"
                b.restart()
                b.coordinator.publishRecovered()

                assertTrue(contacts(b).isEmpty())
                assertTrue(unpublished(b).single().resumable.isEmpty())
            }
        }
    }

    private fun contacts(party: TestParty) = party.chatStore.installationDao().activeContacts()
    private fun states(party: TestParty) = party.e2ee.relationships().map { it.state }

    private fun review(mode: PairingMode = PairingMode.IdentityOnly): PairingSession =
        bob.import(alice.export(alice.start(mode)))

    private fun paired(): PairingSession = bob.approve(review(), alice)

    private fun routed(): PairingSession = bob.approve(bob.import(alice.export(alice.startRouted())), alice)

    private fun publish(party: TestParty, session: PairingSession) =
        party.coordinator.publishContact(session.id) as PublicationResult.Published

    private fun refusal(party: TestParty, session: PairingSession) =
        (party.coordinator.publishContact(session.id) as PublicationResult.Rejected).error.code

    private fun unpublished(party: TestParty) =
        (party.coordinator.unpublishedTrust() as Admission.Accepted).value

    private fun revoke(party: TestParty, relationshipId: String, fingerprint: String) =
        party.coordinator.revokeUnpublishedTrust(relationshipId, fingerprint)

    private fun replaceUnpublished(session: PairingSession, relationshipId: String) =
        bob.coordinator.approveReplacingUnpublished(
            session.id, session.review!!, relationshipId,
        )

    /** What earlier builds could leave: an active session whose route was never recorded. */
    private fun forgetRoutes(party: TestParty) = party.chatStore.supportDatabase().execSQL("DELETE FROM route")

    /** Trust that no session record explains: the row is gone, the relationship remains. */
    private fun orphan(): String {
        val session = paired()
        bob.coordinator.store.delete(session.id)
        return session.relationshipId!!.toHex()
    }

    private fun lifecycle(party: TestParty = bob, sessionsAvailable: Boolean = true) = LifecycleEngine(
        RoomLifecycleStore(party.chatStore),
        E2eeTrustRevoker(party.e2ee),
        PairingRouteSessions { party.coordinator.takeIf { sessionsAvailable } },
        { party.transport },
        { _, _ -> false },
        { _, _, _ -> Admission.Accepted(Unit) },
        System::currentTimeMillis,
    )

    private fun activeRoute(contactId: String) = bob.chatStore.transportDao().activeRoute(contactId)

    private fun envelope(from: TestParty, session: PairingSession): ByteArray {
        val event = ChatEvent(UUID.randomUUID(), Instant.now(), ChatContent.Text("hi", null))
        val bytes = (createChatCodec().encode(event, CodecLimits(4_096, 4)) as CodecResult.Value).value
        return from.e2ee.seal(session.relationshipId!!, bytes).envelopeBytes()
    }

    private fun deliver(from: TestParty, envelope: ByteArray) =
        InboundAcceptor(bob.chatStore, bob.e2ee, bob.transport!!.endpoint)
            .accept(envelope, PacketRoute(from.transport!!.endpoint, bob.transport.endpoint))

    @Test
    fun disconnectedContactWithAnUnrecordedRouteNeverRegainsOne() {
        val session = routed()
        assertEquals(Route.Active, bob.routeResult(session).ok().route)
        val contactId = contacts(bob).single().id
        forgetRoutes(bob)
        lifecycle().disconnect(contactId)

        bob.restart()
        assertEquals(Route.Active, bob.coordinator.publishRecovered().published.single().session.route)
        assertTrue(bob.routeResult(session) is PairingResult.Rejected)
        assertNull(activeRoute(contactId))

        // Only a new relationship of the same contact may have a route again.
        val replaced = bob.approveResult(
            bob.import(alice.export(alice.startRouted())), alice, contactId,
        ).ok()
        assertEquals(Route.Active, bob.routeResult(replaced).ok().route)
        assertNotNull(activeRoute(contactId))
    }

    @Test
    fun pendingRouteIsNotPromotedEvenWhenLifecycleRecoveryNeverRan() {
        val session = routed()
        publish(bob, session)
        val contactId = contacts(bob).single().id
        lifecycle(sessionsAvailable = false).disconnect(contactId)
        bob.restart()
        assertTrue(bob.session(session).needsRoute())

        assertEquals(ErrorCode.RouteUnavailable, bob.routeResult(session).rejected().code)
        assertEquals(0, bob.transport!!.redeemCalls)
        assertNull(activeRoute(contactId))
    }

    @Test
    fun disconnectDuringRedemptionPreventsPromotionWithoutLifecycleRecovery() {
        val session = routed()
        publish(bob, session)
        val contactId = contacts(bob).single().id
        bob.transport!!.onRedeem = { lifecycle(sessionsAvailable = false).disconnect(contactId) }
        assertEquals(ErrorCode.RouteUnavailable, bob.routeResult(session).rejected().code)
        assertNull(activeRoute(contactId))
    }

    @Test
    fun blockSurvivesRemovalAndRefusesRePairing() {
        val session = paired()
        publish(bob, session)
        val contactId = contacts(bob).single().id
        lifecycle().setBlocked(contactId, true)
        lifecycle().remove(contactId, deleteHistory = true)
        runBlocking { lifecycle().runCleanup() }
        assertTrue(contacts(bob).isEmpty())

        val again = bob.coordinator.importPairing(
            alice.export(alice.start(PairingMode.IdentityOnly)),
            us.voidpoint.arqs.chat.contract.PairingSource.Paste,
        )
        assertEquals(ErrorCode.Blocked, again.rejected().code)
        assertTrue(bob.coordinator.publishRecovered().published.isEmpty())
        assertTrue(contacts(bob).isEmpty())
    }

    @Test
    fun packetsOfAContinuedContactWaitForItsNewRoute() {
        bob.routeResult(routed()).ok()
        val contactId = contacts(bob).single().id
        TestParty(relay = relay).use { reinstalled ->
            val paired = bob.approveResult(
                bob.import(reinstalled.export(reinstalled.startRouted())), reinstalled, contactId,
            ).ok()
            val theirs = reinstalled.approve(reinstalled.import(bob.export(paired)), bob)
            publish(bob, paired)
            val message = envelope(reinstalled, theirs)
            assertNull(activeRoute(contactId))
            assertEquals(InboundDisposition.Release(AckReason.DeferredCustody), deliver(reinstalled, message))

            bob.routeResult(paired).ok()
            assertEquals(InboundDisposition.Release(AckReason.Committed), deliver(reinstalled, message))
        }
    }

    @Test
    fun aChosenContactIsNotDroppedWhenTheIdentityAlreadyHasOne() {
        publish(bob, paired())
        val own = contacts(bob).single()
        bob.e2ee.revokeRelationship(bob.e2ee.relationships().single().relationshipId)
        bob.chatStore.installationDao().updateContact(own.copy(trust = Trust.Revoked))
        TestParty(relay = relay).use { carol ->
            publish(bob, bob.approve(bob.import(carol.export(carol.start(PairingMode.IdentityOnly))), carol))
            val other = contacts(bob).single { it.id != own.id }

            val result = bob.approveResult(review(), alice, other.id)

            assertEquals(ErrorCode.PairingMismatch, result.rejected().code)
            assertEquals(other, bob.chatStore.installationDao().contact(other.id))
            assertEquals(1, states(bob).count { it == RelationshipState.ACTIVE })
        }
    }

    @Test
    fun publishesOneVerifiedContactAndConversationOnce() {
        val session = paired()
        val first = publish(bob, session)
        assertTrue(first.changed)
        val contact = contacts(bob).single()
        assertEquals(alice.identity, contact.identityId)
        assertEquals(alice.identity, contact.activeIdentityId)
        assertEquals(session.relationshipId!!.toHex(), contact.relationshipId)
        assertEquals(Trust.Verified, contact.trust)
        assertFalse(contact.blocked)
        val dao = bob.chatStore.installationDao()
        assertEquals(contact.id, dao.conversation(contact.conversationId)!!.contactId)

        bob.clock.nowMillis += 1000
        bob.restart()
        val again = publish(bob, session)
        assertFalse(again.changed)
        assertEquals(first.contactId, again.contactId)
        assertEquals(contact, contacts(bob).single())
        assertTrue(bob.coordinator.publishRecovered().failed.isEmpty())
        assertEquals(1, contacts(bob).size)
    }

    @Test
    fun crashAfterEngineCommitRecoversTheSameSessionAndPublishesOnce() {
        val session = review()
        // The intent is recorded and the engine commits, but the completion record is lost.
        bob.protector.wrapsBeforeFailure = 1
        bob.protector.wrapFailure = false
        assertTrue(bob.approveResult(session, alice) is PairingResult.Rejected)
        bob.protector.wrapFailure = null
        val relationship = bob.e2ee.relationships().single().relationshipId
        bob.restart()
        bob.clock.nowMillis += 60 * 60 * 1000

        // The recorded decision is completed, so nothing waits for the user.
        assertEquals(1, bob.coordinator.publishRecovered().published.size)
        assertTrue(bob.coordinator.recoverPending().sessions.isEmpty())
        assertEquals(relationship, bob.session(session).relationshipId)
        bob.coordinator.publishRecovered()

        assertEquals(relationship.toHex(), contacts(bob).single().relationshipId)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
    }

    @Test
    fun startupRecoveryPublishesPairedSessionsAfterProcessDeath() {
        val session = paired()
        bob.restart()
        val recovery = bob.coordinator.publishRecovered()
        assertEquals(listOf(session.id), recovery.published.map { it.session.id })
        assertEquals(session.relationshipId!!.toHex(), contacts(bob).single().relationshipId)
    }

    @Test
    fun routeRetryPublishesFirstAndTheRouteRowBelongsToThatContact() {
        val session = routed()
        var publishedBeforeRedemption = 0
        bob.transport!!.onRedeem = { publishedBeforeRedemption = contacts(bob).size }
        assertEquals(Route.Active, bob.routeResult(session).ok().route)
        assertEquals(1, publishedBeforeRedemption)
        val contact = contacts(bob).single()
        assertEquals(relay.links.single().id.toString(), bob.chatStore.transportDao().activeRoute(contact.id)!!.linkId)
    }

    @Test
    fun routeVerifiedWithoutAServerIsReverifiedAndRecordedOnceAServerExists() {
        val session = routed()
        assertEquals(Route.Active, bob.routeResult(session).ok().route)
        val contactId = contacts(bob).single().id
        forgetRoutes(bob)
        assertNull(bob.chatStore.transportDao().activeRoute(contactId))

        bob.restart()
        val recovered = bob.coordinator.publishRecovered().published.single()
        assertEquals(Route.Pending, recovered.session.route)
        assertEquals(Route.Active, bob.routeResult(session).ok().route)
        assertNotNull(bob.chatStore.transportDao().activeRoute(contactId))
        assertEquals("the existing link is adopted", 1, bob.transport!!.redeemCalls)
    }

    @Test
    fun routeFailureLeavesAPublishedContactThatCannotBeDiscarded() {
        val session = routed()
        bob.transport!!.redeemFailure = TransportFailure.Conflict
        assertTrue(bob.routeResult(session) is PairingResult.Rejected)
        assertEquals(1, contacts(bob).size)
        assertTrue(bob.coordinator.discardPending(session.id) is PairingResult.Rejected)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
    }

    @Test
    fun removedAndBlockedContactsAreNotRepublished() {
        val session = paired()
        publish(bob, session)
        val dao = bob.chatStore.installationDao()
        val contact = contacts(bob).single()
        // Removal recorded, revocation not yet run.
        dao.retireContact(contact.id, 5, 5)
        assertEquals(ErrorCode.Cancelled, refusal(bob, session))
        assertTrue(contacts(bob).isEmpty())

        // A block survives retirement.
        dao.updateContact(dao.contact(contact.id)!!.copy(blocked = true))
        assertEquals(ErrorCode.Blocked, refusal(bob, session))
        assertEquals(ErrorCode.Blocked, bob.coordinator.importPairing(
            alice.export(alice.start(PairingMode.IdentityOnly)),
            us.voidpoint.arqs.chat.contract.PairingSource.Paste,
        ).rejected().code)
        assertTrue(contacts(bob).isEmpty())
    }

    @Test
    fun revokedTrustIsNotPublished() {
        val session = paired()
        bob.e2ee.revokeRelationship(session.relationshipId!!)
        assertEquals(ErrorCode.ReplacementRequired, refusal(bob, session))
        assertTrue(bob.coordinator.publishRecovered().published.isEmpty())
        assertTrue(contacts(bob).isEmpty())
    }

    @Test
    fun freshApprovalOfTheSameIdentityReusesItsContactAndConversation() {
        publish(bob, paired())
        val before = contacts(bob).single()
        bob.e2ee.revokeRelationship(bob.e2ee.relationships().single().relationshipId)
        bob.chatStore.installationDao().updateContact(before.copy(trust = Trust.Revoked))

        val again = paired()
        publish(bob, again)
        val after = contacts(bob).single()
        assertEquals(before.id, after.id)
        assertEquals(before.conversationId, after.conversationId)
        assertEquals(Trust.Verified, after.trust)
        assertEquals(again.relationshipId!!.toHex(), after.relationshipId)
    }

    @Test
    fun unavailableProtectedKeysPublishNothingAndRevokeNothing() {
        val session = paired()
        val relationship = session.relationshipId!!.toHex()
        bob.protector.unwrapFailure = false
        assertEquals(ErrorCode.KeyUnavailable, refusal(bob, session))
        val recovery = bob.coordinator.publishRecovered()
        assertEquals(1, recovery.unreadable.size)
        assertTrue(recovery.published.isEmpty())
        val revocation = revoke(bob, relationship, alice.identity) as Admission.Rejected
        assertEquals(ErrorCode.KeyUnavailable, revocation.error.code)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))

        bob.protector.unwrapFailure = null
        publish(bob, session)
        assertEquals(1, contacts(bob).size)
    }

    @Test
    fun unpublishedTrustIsListedWithTheSessionThatCanFinishIt() {
        val session = paired()
        val listed = unpublished(bob).single()
        assertEquals(alice.identity, listed.peerFingerprint)
        assertEquals(listOf(session.id), listed.resumable)
        publish(bob, session)
        assertTrue(unpublished(bob).isEmpty())
        assertTrue(revoke(bob, listed.relationshipId, alice.identity) is Admission.Rejected)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))
    }

    @Test
    fun ownerlessTrustSurvivesRecoveryAndCancellationThenIsExplicitlyReplaced() {
        val old = orphan()
        bob.restart()
        bob.coordinator.recoverPending()
        bob.coordinator.publishRecovered()
        assertTrue(contacts(bob).isEmpty())
        assertTrue(unpublished(bob).single().resumable.isEmpty())

        val again = review()
        assertEquals(ErrorCode.ReplacementRequired, bob.approveResult(again, alice).rejected().code)
        bob.coordinator.declinePairing(again.id).ok()
        assertEquals("cancelling keeps trust", listOf(RelationshipState.ACTIVE), states(bob))

        val third = review()
        assertEquals(ErrorCode.PairingMismatch, replaceUnpublished(third, "00".repeat(32)).rejected().code)
        val replaced = replaceUnpublished(third, old).ok()
        assertTrue(replaced.replacing)
        assertEquals(RelationshipState.REVOKED, bob.e2ee.relationships().single {
            it.relationshipId.toHex() == old
        }.state)
        publish(bob, replaced)
        assertEquals(replaced.relationshipId!!.toHex(), contacts(bob).single().relationshipId)
    }

    @Test
    fun ownerlessReplacementInterruptedAfterCommitFinishesAfterRestart() {
        val old = orphan()
        val session = review()
        bob.protector.wrapsBeforeFailure = 1
        bob.protector.wrapFailure = false
        assertTrue(replaceUnpublished(session, old) is PairingResult.Rejected)
        bob.protector.wrapFailure = null
        bob.restart()

        val finished = bob.approve(bob.coordinator.recoverPending().sessions.single(), alice)
        publish(bob, finished)
        assertEquals(finished.relationshipId!!.toHex(), contacts(bob).single().relationshipId)
        assertEquals(1, states(bob).count { it == RelationshipState.ACTIVE })
    }

    @Test
    fun explicitRevocationNeedsTheShownFingerprintAndAllowsFreshPairing() {
        val old = orphan()
        val wrong = revoke(bob, old, bob.identity) as Admission.Rejected
        assertEquals(ErrorCode.VerificationRequired, wrong.error.code)
        assertEquals(listOf(RelationshipState.ACTIVE), states(bob))

        assertTrue(revoke(bob, old, alice.identity) is Admission.Accepted)
        bob.restart()
        assertTrue(revoke(bob, old, alice.identity) is Admission.Accepted)
        assertTrue(unpublished(bob).isEmpty())

        val fresh = paired()
        publish(bob, fresh)
        assertEquals(fresh.relationshipId!!.toHex(), contacts(bob).single().relationshipId)
    }

    @Test
    fun revocationCancelsTheSessionsThatCouldPublishTheTrust() {
        val session = paired()
        assertTrue(revoke(bob, session.relationshipId!!.toHex(), alice.identity) is Admission.Accepted)
        assertEquals(PairingStage.Cancelled, bob.session(session).stage)
        assertTrue(bob.coordinator.publishRecovered().published.isEmpty())
        assertTrue(contacts(bob).isEmpty())
    }

    @Test
    fun explicitContinuityKeepsTheContactAndRetiresTheOldKeysRoute() {
        bob.routeResult(routed()).ok()
        val before = contacts(bob).single()
        TestParty(relay = relay).use { reinstalled ->
            val review = bob.import(reinstalled.export(reinstalled.startRouted()))
            val replaced = bob.approveResult(review, reinstalled, before.id).ok()
            bob.restart()
            bob.coordinator.publishRecovered()

            val after = contacts(bob).single()
            assertEquals(before.id, after.id)
            assertEquals(before.conversationId, after.conversationId)
            assertEquals(reinstalled.identity, after.activeIdentityId)
            assertEquals(replaced.relationshipId!!.toHex(), after.relationshipId)
            assertTrue(after.updatedAtMs > before.updatedAtMs)
            assertNull(bob.chatStore.transportDao().activeRoute(after.id))
            // The old link is queued for revocation, and still is after the restart.
            assertEquals(
                1,
                bob.chatStore.transportDao().dueCleanup(Long.MAX_VALUE, 100).count { it.targetKind.endsWith("Link") },
            )

            assertEquals(Route.Active, bob.routeResult(replaced).ok().route)
            assertEquals(1L, bob.chatStore.transportDao().activeRoute(after.id)!!.generation)
        }
    }
}
