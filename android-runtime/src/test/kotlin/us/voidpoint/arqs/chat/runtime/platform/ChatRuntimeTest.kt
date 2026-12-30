package us.voidpoint.arqs.chat.runtime.platform

import java.util.UUID
import us.voidpoint.arqs.chat.contract.SessionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.core.inbound.PollReport
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.pairing.PeerConfirmation
import us.voidpoint.arqs.chat.runtime.pairing.ok
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.complete
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.platform.harness.respond
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState

private const val DAY_MS = 24L * 3600 * 1000

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ChatRuntimeTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node() = Node(network).also { nodes += it }
    private fun connected() = node().let { a -> node().let { b -> connect(a, b); a to b } }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    @Test
    fun aNotificationCannotPassForSomeoneYouNicknamed() = runBlocking {
        val alice = node()
        val bob = node()
        val carol = node()
        connect(alice, bob)
        connect(alice, carol)
        // Alice calls Bob by the name that Carol shares for herself.
        val dao = alice.chat.installationDao()
        val named = dao.contact(alice.contactId(bob))!!
        dao.updateContact(named.copy(nickname = dao.contact(alice.contactId(carol))!!.peerName))

        carol.send(alice, "it is me")
        carol.runtime.sync()
        alice.runtime.sync()

        val title = alice.sink.posted.single { it.text == "it is me" }.title!!
        assertTrue(title, title != named.peerName && carol.identity.take(8) in title)
    }

    @Test
    fun backgroundSyncDeliversNotifiesAndSettlesTheReceipt() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "hello")
        alice.runtime.sync()
        bob.runtime.sync()

        assertEquals(listOf("hello"), bob.history(alice).map { it.content }.filter { it == "hello" })
        assertEquals(listOf("hello"), bob.sink.posted.map { it.text })

        alice.runtime.sync()
        val sent = alice.history(bob).single { it.content == "hello" }
        assertEquals(Evidence.PeerAccepted, sent.evidence)
        val item = alice.outbox(bob).single()
        assertEquals(OutboxState.Terminal, item.state)
        assertNull("delivered plaintext is dropped from the outbox", item.payload)
        assertTrue(alice.scheduler.periodic > 0)
    }

    @Test
    fun aSendRightAfterARestartIsSubmitted() = runBlocking {
        val (alice, bob) = connected()
        alice.restart()
        alice.send(bob, "cold")
        alice.runtime.drain()
        assertEquals(1, alice.submitted.size)
        assertNull(alice.outbox(bob).single().lastError)
    }

    @Test
    fun serverSwitchRevokesOldLinksAndSendsNoQueuedHistory() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "queued")
        alice.runtime.lifecycle.switchServer("https://other.example")
        alice.restart()
        alice.runtime.sync()
        assertTrue(alice.submitted.isEmpty())
        assertTrue(network.links.links.isEmpty())
        assertEquals("queued", alice.history(bob).single().content)
    }

    @Test
    fun ownNameIsPublishedByMaintenance() = runBlocking {
        val (alice, bob) = connected()
        alice.runtime.lifecycle.setOwnName("Alice")
        alice.runtime.sync()
        alice.runtime.sync()
        bob.runtime.sync()
        assertEquals("Alice", bob.chat.installationDao().contact(bob.contactId(alice))!!.peerName)
        assertEquals("queued once per revision", 1, alice.submitted.size)
    }

    @Test
    fun retryBudgetAndDeadlinesSurviveProcessDeathWithoutBurst() = runBlocking {
        val (alice, bob) = connected()
        // Two chats, because a later text of one chat waits for the earlier one.
        val carol = node()
        connect(alice, carol)
        fun attempts() = alice.attempts(bob) + alice.attempts(carol)
        alice.submitFailure = TransportFailure.Temporary
        alice.send(bob, "one")
        alice.send(carol, "two")
        alice.runtime.drain()
        val before = attempts()
        assertEquals(2, alice.submitted.size)

        repeat(3) {
            alice.restart()
            alice.runtime.sync()
        }
        assertEquals("nothing is due yet", 2, alice.submitted.size)
        val restarted = attempts()
        assertEquals(before.map { it.packetId }, restarted.map { it.packetId })
        assertEquals(before.map { it.retryDeadlineMs }, restarted.map { it.retryDeadlineMs })
        assertEquals(before.map { it.nextRetryAtMs }, restarted.map { it.nextRetryAtMs })
        assertTrue(alice.scheduler.delays.last() > 0)

        // Long overdue: each packet is tried once, not once per missed deadline.
        alice.now += 20L * 3600 * 1000
        alice.restart()
        alice.runtime.drain()
        alice.runtime.drain()
        assertEquals(4, alice.submitted.size)
        val after = attempts()
        assertEquals(listOf(1, 1), after.map { it.retryCount })
        assertEquals(before.map { it.retryDeadlineMs }, after.map { it.retryDeadlineMs })
        assertEquals(alice.submitted.take(2).map { it.id }.toSet(), alice.submitted.drop(2).map { it.id }.toSet())
    }

    @Test
    fun peerCommunicationTriggersPostExpiryResendOnceAcrossRestarts() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "unread")
        alice.runtime.drain()
        val original = alice.attempts(bob).single()
        assertNotNull(original.serverExpiresAtMs)
        network.inboxes[bob.endpoint]!!.clear() // the server dropped it at expiry
        alice.now += 8 * DAY_MS
        alice.restart()
        alice.runtime.sync()
        assertEquals("expiry alone resends nothing", 1, alice.submitted.size)

        bob.send(alice, "are you there")
        bob.runtime.drain()
        alice.runtime.sync()
        val resent = alice.attempts(bob).filter { it.outboxId == original.outboxId }
        assertEquals(2, resent.size)
        assertNotEquals(original.packetId, resent.last().packetId)
        assertEquals(1, alice.outbox(bob).single { it.id == original.outboxId }.postExpiryCount)

        alice.restart()
        bob.send(alice, "again")
        bob.runtime.drain()
        alice.runtime.sync()
        val item = alice.outbox(bob).single { it.id == original.outboxId }
        assertEquals("spacing is persisted", 1, item.postExpiryCount)
    }

    @Test
    fun deferredInputIsReprocessedAfterPublication() = runBlocking {
        val alice = node()
        val bob = node()
        val (relationship, response) = respond(alice, bob)
        bob.publish(alice, relationship)
        val link = java.util.UUID.randomUUID()
        bob.route(alice, link)
        bob.send(alice, "early")
        bob.runtime.drain()

        alice.runtime.sync()
        assertEquals("held in custody and acknowledged", 0, network.inboxes[alice.endpoint]!!.size)
        assertEquals(1, alice.runtime.deferredStatus()!!.pending)

        complete(alice, response)
        alice.publish(bob, relationship)
        alice.route(bob, link)
        alice.restart()
        alice.runtime.onPublished()

        assertEquals(listOf("early"), alice.history(bob).map { it.content })
        assertEquals(listOf("early"), alice.sink.posted.map { it.text })
        assertEquals(0, alice.runtime.deferredStatus()!!.pending)
    }

    /** A route pairing approved on both sides, with no publication by anyone. */
    private fun approvedRoutePairing(alice: Node, bob: Node) = runBlocking {
        val invitation = alice.runtime.pairing().startPairing(PairingMode.Combined, null).ok()
        alice.runtime.pairing().prepareRouteOffer(invitation.id).ok()
        val imported = bob.runtime.pairing().importPairing(alice.export(invitation.id), PairingSource.Paste).ok()
        bob.runtime.pairing().approvePairing(
            imported.id, imported.review!!, null,
        ).ok()
        val response = alice.runtime.pairing()
            .importPairing(bob.export(imported.id), PairingSource.Paste).ok()
        alice.runtime.pairing().approvePairing(
            response.id, response.review!!, null,
        ).ok()
    }

    private fun Node.contacts() = chat.installationDao().activeContacts()

    private fun Node.confirmations() = chat.pairingSessionDao().sessions().mapNotNull { row ->
        runCatching { runtime.pairing().session(SessionId(java.util.UUID.fromString(row.id))) }.getOrNull()
            ?.peerConfirmation
    }

    @Test
    fun successNeedsAuthenticatedTrafficFromThePeerOnBothSides() = runBlocking {
        val alice = node()
        val bob = node()
        listOf(alice to "Alice", bob to "Bob").forEach { (node, name) ->
            node.chat.installationDao().updateInstallation(node.chat.installation()!!.copy(displayName = name))
        }
        approvedRoutePairing(alice, bob)
        assertEquals(listOf(PeerConfirmation.Awaited), alice.confirmations())
        assertEquals(listOf(PeerConfirmation.Awaited), bob.confirmations())

        repeat(3) {
            bob.runtime.sync()
            alice.runtime.sync()
        }

        assertEquals(listOf(PeerConfirmation.Confirmed), alice.confirmations())
        assertEquals(listOf(PeerConfirmation.Confirmed), bob.confirmations())
    }

    @Test
    fun aCrashBeforePublicationIsRecoveredOnceBeforeRoutesAndDeferredInput() = runBlocking {
        val alice = node()
        val bob = node()
        approvedRoutePairing(alice, bob)
        assertTrue(alice.contacts().isEmpty())
        alice.restart()
        bob.restart()

        val first = bob.runtime.maintain()!!
        assertEquals(0, first.publicationProblems)
        assertEquals(1, first.routesEstablished)
        assertEquals(alice.identity, bob.contacts().single().activeIdentityId)
        assertEquals(1, alice.runtime.maintain()!!.routesEstablished)
        assertEquals(1, network.links.links.size)

        bob.restart()
        bob.runtime.maintain()
        assertEquals("published exactly once", 1, bob.contacts().size)

        val conversation = java.util.UUID.fromString(alice.contacts().single().conversationId)
        alice.runtime.outbound.send(
            SendText(java.util.UUID.randomUUID(), ConversationId(conversation), "routed", null),
        )
        alice.runtime.sync()
        bob.runtime.sync()
        assertEquals(listOf("routed"), bob.sink.posted.map { it.text })
    }

    @Test
    fun deferredInputIsAcceptedInTheSamePassThatPublishesAfterACrash() = runBlocking {
        val alice = node()
        val bob = node()
        val invitation = alice.runtime.pairing().startPairing(PairingMode.IdentityOnly, null).ok()
        val imported = bob.runtime.pairing().importPairing(alice.export(invitation.id), PairingSource.Paste).ok()
        bob.runtime.pairing().approvePairing(
            imported.id, imported.review!!, null,
        ).ok()
        val relationship = bob.party.e2ee.relationships().single().relationshipId
        bob.runtime.maintain()
        val link = java.util.UUID.randomUUID()
        val contact = bob.contacts().single()
        bob.route(alice, link, contact.id)
        val admitted = bob.runtime.outbound.send(
            SendText(
                java.util.UUID.randomUUID(),
                ConversationId(java.util.UUID.fromString(contact.conversationId)), "early", null,
            ),
        )
        assertTrue(admitted is Admission.Accepted)
        bob.runtime.drain()
        assertEquals(1, bob.submitted.size)
        assertEquals(relationship.toHex(), contact.relationshipId)
        alice.runtime.sync()
        assertEquals(1, alice.runtime.deferredStatus()!!.pending)

        val response = alice.runtime.pairing().importPairing(bob.export(imported.id), PairingSource.Paste).ok()
        alice.runtime.pairing().approvePairing(
            response.id, response.review!!, null,
        ).ok()
        alice.restart()
        val first = alice.runtime.maintain()!!
        val published = alice.contacts().single()
        assertEquals(bob.identity, published.activeIdentityId)
        assertEquals("no route row yet, so it stays in custody", 0, first.deferredAccepted)

        alice.route(bob, link, published.id)
        alice.restart()
        assertEquals(1, alice.runtime.maintain()!!.deferredAccepted)
        assertEquals(listOf("early"), alice.sink.posted.map { it.text })
    }

    @Test
    fun routeRetriesBackOffAcrossRestartsAndHonourRetryAfter() = runBlocking {
        val alice = node()
        val bob = node()
        approvedRoutePairing(alice, bob)
        bob.redeemFailure = TransportFailure.RateLimited
        bob.redeemRetryAfter = 7_200
        bob.runtime.maintain()
        assertEquals(1, bob.redeems)
        repeat(3) {
            bob.now += 3_600_000L / 2
            bob.restart()
            bob.runtime.maintain()
        }
        assertEquals("the server's hint outlasts the schedule and restarts", 1, bob.redeems)

        bob.now += 3_600_000L
        bob.redeemRetryAfter = null
        bob.runtime.maintain()
        bob.runtime.maintain()
        assertEquals(2, bob.redeems)
        bob.now += 120_001
        bob.redeemFailure = null
        assertEquals(1, bob.runtime.maintain()!!.routesEstablished)
    }

    @Test
    fun pendingOfferCleanupEndsAfterAServerSwitchOnceTheCodeHasExpired() = runBlocking {
        val alice = node()
        val pairing = alice.runtime.pairing()
        val start = pairing.startPairing(PairingMode.Combined, null).ok()
        pairing.prepareRouteOffer(start.id).ok()
        pairing.cancelPairing(start.id).ok()
        alice.runtime.maintain()
        assertEquals(1, alice.runtime.pairing().recoverPending().cleanupPending.size)

        alice.runtime.lifecycle.switchServer("https://other.example")
        alice.party.clock.nowMillis += 800_000
        alice.runtime.maintain()
        val recovery = alice.runtime.pairing().recoverPending()
        assertTrue(recovery.cleanupPending.isEmpty())
        assertEquals(listOf(start.id), recovery.linkMayRemain)
    }

    @Test
    fun anApprovedRouteRepairIsRetriedByMaintenanceAfterARestart() = runBlocking {
        val (alice, bob) = connected()
        // The harness lists their one link from each side; the relay reports it once.
        val links = network.links.links.distinctBy { it.id }
        network.links.links.clear()
        network.links.links += links
        for (node in listOf(alice, bob)) {
            node.routeOnlyEnabled = true
            node.restart()
        }
        val offering = alice.runtime.pairing()
        val start = offering.startPairing(PairingMode.RouteOnly, alice.contactId(bob)).ok()
        val offered = offering.prepareRouteOffer(start.id).ok()
        val bytes = (offering.exportPairing(offered.id) as Admission.Accepted<PairingBytes>).value
        val answering = bob.runtime.pairing()
        val review = answering.importPairing(bytes, PairingSource.Camera).ok()
        answering.approvePairing(review.id, review.review!!, null).ok()

        bob.restart()
        assertEquals(1, bob.runtime.maintain()!!.routesEstablished)
        assertTrue(bob.runtime.pairing().exportPairing(review.id) is Admission.Accepted)
    }

    @Test
    fun aRefusedLinkCodeIsNotRedeemedAgain() = runBlocking {
        val alice = node()
        val bob = node()
        approvedRoutePairing(alice, bob)
        bob.redeemFailure = TransportFailure.Conflict
        repeat(4) {
            bob.runtime.maintain()
            bob.now += DAY_MS
            bob.restart()
        }
        assertEquals(1, bob.redeems)
    }

    @Test
    fun aFailedProfileIsNotRearmedByLaterPasses() = runBlocking {
        val (alice, bob) = connected()
        alice.submitFailure = TransportFailure.Invalid
        alice.runtime.lifecycle.setOwnName("Alice")
        repeat(4) {
            alice.runtime.sync()
            alice.now += DAY_MS
            alice.restart()
        }
        assertEquals(1, alice.submitted.size)

        alice.submitFailure = null
        alice.runtime.lifecycle.setOwnName("Alicia")
        alice.runtime.sync()
        assertEquals(2, alice.submitted.size)
        bob.runtime.sync()
        assertEquals("Alicia", bob.chat.installationDao().contact(bob.contactId(alice))!!.peerName)
    }

    @Test
    fun anUnavailableIdentityCausesNoWakeLoop() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "waiting")
        alice.runtime.drain()
        alice.submitFailure = TransportFailure.Temporary
        alice.send(bob, "due")
        alice.party.protector.unwrapFailure = false
        alice.restart()
        alice.now += DAY_MS
        alice.runtime.sync()
        assertTrue(alice.scheduler.delays.isEmpty())
        assertEquals(1, alice.scheduler.periodic)
        assertEquals(60_000, alice.runtime.workWaitMs())
        assertEquals(1, alice.submitted.size)
    }

    @Test
    fun startingAndLocalChangesRegisterTheCatchUpJob() = runBlocking {
        val (alice, _) = connected()
        alice.runtime.onLocalChange()
        assertEquals(1, alice.scheduler.periodic)
        alice.runtime.start()
        assertTrue(alice.scheduler.periodic >= 2)
        alice.runtime.stop()
    }

    @Test
    fun routeRetriesWaitUntilDisabledRoutesAreGivenUp() = runBlocking {
        val (alice, bob) = connected()
        // An unreadable session may still own a route, so it cannot be declared given up.
        alice.chat.pairingSessionDao().saveSession(
            PairingSessionEntity(java.util.UUID.randomUUID().toString(), byteArrayOf(1, 2, 3)),
        )
        alice.runtime.lifecycle.disconnect(alice.contactId(bob))
        alice.restart()
        val report = alice.runtime.maintain()!!
        assertFalse(report.routeRetriesAllowed)
        assertEquals("the unreadable row is surfaced", 1, report.publicationProblems)
        assertEquals(1, alice.runtime.publication!!.unreadable.size)

        assertTrue(bob.runtime.maintain()!!.routeRetriesAllowed)
    }

    @Test
    fun aMissingLinkNeedsASecondLaterObservationAndTrustStays() = runBlocking {
        val (alice, bob) = connected()
        val links = network.links.links.toList()
        network.links.links.clear()
        assertEquals(0, alice.runtime.maintain()!!.linksPaused)
        assertEquals("too soon to confirm", 0, alice.runtime.maintain()!!.linksPaused)

        network.links.links += links
        alice.now += 61_000
        assertEquals(0, alice.runtime.maintain()!!.linksPaused)
        network.links.links.clear()
        assertEquals("a link seen again starts over", 0, alice.runtime.maintain()!!.linksPaused)

        alice.now += 61_000
        alice.restart()
        assertEquals(1, alice.runtime.maintain()!!.linksPaused)
        fun route() = alice.chat.transportDao().activeRoute(alice.contactId(bob))!!.status
        assertEquals(RouteState.Unavailable, route())
        assertNotNull(alice.chat.installationDao().contact(alice.contactId(bob))!!.activeIdentityId)

        // Text that was waiting goes out once the same link is listed again, also after a restart.
        alice.now += DAY_MS
        alice.restart()
        assertEquals(0, alice.runtime.maintain()!!.linksPaused)
        assertEquals("still missing", RouteState.Unavailable, route())
        network.links.links += links.map { it.copy(id = UUID.randomUUID()) }
        alice.runtime.maintain()
        assertEquals("another link restores nothing", RouteState.Unavailable, route())
        network.links.links.clear()
        network.links.links += links
        alice.runtime.maintain()
        assertEquals(RouteState.Active, route())
    }

    @Test
    fun aPollThatCanMoveNothingIsNotASuccessfulReceive() = runBlocking {
        val (alice, bob) = connected()
        val route = alice.chat.transportDao().activeRoute(alice.contactId(bob))!!
        alice.chat.transportDao().updateRoute(route.copy(status = RouteState.Pending))
        // Nothing can be held either, so the packet has to stay on the server.
        alice.chat.supportDatabase().execSQL(
            "CREATE TRIGGER fail_hold BEFORE INSERT ON quarantine BEGIN SELECT RAISE(ABORT, 'x'); END",
        )
        bob.send(alice, "waiting")
        bob.runtime.sync()
        repeat(3) { alice.runtime.receive(0) }
        assertEquals(RuntimeHealth.Area.Receiving, alice.runtime.health.current()?.area)
        assertNull(alice.runtime.health.lastReceivedAtMs)
    }

    @Test
    fun aFailedListingPausesNothing() = runBlocking {
        val (alice, bob) = connected()
        network.links.links.clear()
        alice.listFailure = TransportFailure.Temporary
        repeat(3) {
            assertEquals(0, alice.runtime.maintain()!!.linksPaused)
            alice.now += DAY_MS
        }
        assertNotNull(alice.chat.transportDao().activeRoute(alice.contactId(bob)))
    }

    @Test
    fun cleanupRevokesLinksAfterADisconnect() = runBlocking {
        val (alice, bob) = connected()
        alice.runtime.lifecycle.disconnect(alice.contactId(bob))
        alice.restart()
        alice.runtime.sync()
        assertTrue(network.links.links.isEmpty())
        assertTrue(alice.runtime.lifecycle.pendingCleanup(alice.contactId(bob)).isEmpty())
        val route = alice.chat.transportDao().route("route-${bob.identity}")!!
        assertEquals(RouteState.Revoked, route.status)
    }

    @Test
    fun onlyOnePollRunsAtATime() = runBlocking {
        val (alice, _) = connected()
        val gate = CompletableDeferred<Unit>()
        alice.pollGate = gate
        val first = async(Dispatchers.Default) { alice.runtime.receive(25) }
        withTimeout(10_000) { while (alice.concurrentPolls == 0) delay(5) }
        assertNull(alice.runtime.receive(0))
        alice.runtime.sync()
        gate.complete(Unit)
        assertTrue(first.await() is PollReport.Processed)
        assertEquals(1, alice.maxConcurrentPolls)
        assertEquals(1, alice.polls)
    }

    @Test
    fun foregroundStartStopAndRestart() = runBlocking {
        val (alice, bob) = connected()
        alice.runtime.start()
        alice.runtime.start()
        bob.runtime.start()
        alice.send(bob, "live")
        alice.runtime.onLocalChange()
        withTimeout(30_000) {
            while (alice.history(bob).none { it.content == "live" && it.evidence == Evidence.PeerAccepted }) delay(10)
        }
        alice.runtime.stop()
        bob.runtime.stop()
        val polls = alice.polls
        delay(200)
        assertEquals("nothing runs after stop", polls, alice.polls)
        assertEquals(1, alice.maxConcurrentPolls)

        alice.runtime.start()
        withTimeout(30_000) { while (alice.polls == polls) delay(5) }
        alice.runtime.stop()
    }

    @Test
    fun lostIdentityStopsTrafficAndBackgroundWork() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "stuck")
        val installation = alice.chat.installation()!!
        alice.chat.installationDao().updateInstallation(installation.copy(identityStatus = IdentityStatus.Lost))
        alice.runtime.sync()
        assertTrue(alice.submitted.isEmpty())
        assertEquals(0, alice.polls)
        assertTrue(alice.scheduler.cancels > 0)
        assertEquals(0, alice.scheduler.periodic)
    }

    @Test
    fun missingCredentialNeitherSubmitsNorSpendsRetries() = runBlocking {
        val (alice, bob) = connected()
        alice.send(bob, "waiting")
        val runtime = alice.newRuntimeWithoutCredential()
        runtime.sync()
        assertTrue(alice.submitted.isEmpty())
        assertTrue(alice.attempts(bob).isEmpty())
        assertTrue("no wake-up loop for work that cannot run", alice.scheduler.delays.isEmpty())
    }

    private fun Node.export(id: us.voidpoint.arqs.chat.contract.SessionId): PairingBytes =
        (runtime.pairing().exportPairing(id) as Admission.Accepted<PairingBytes>).value
}
