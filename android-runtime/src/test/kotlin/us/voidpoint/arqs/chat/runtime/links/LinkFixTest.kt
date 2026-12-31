package us.voidpoint.arqs.chat.runtime.links

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.LinkFixResult
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.Trust

/** Fix link between real installations over a relay that delivers only along its links. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkFixTest {
    private val network = Network().apply { needsLink = true }
    private val nodes = mutableListOf<Node>()
    private fun node(groups: Boolean = false) = Node(network, groups = groups).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private suspend fun settle(rounds: Int = 4) = repeat(rounds) { nodes.forEach { it.runtime.sync() } }

    private fun pass(ms: Long) {
        nodes.forEach {
            it.now += ms
            it.party.clock.nowMillis += ms
        }
        network.links.codeExpiresAt = { nodes.first().now / 1000 + 600 }
    }

    private suspend fun pair(): Pair<Node, Node> {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        settle()
        return alice to bob
    }

    /** The server loses the links, and both apps notice. */
    private suspend fun loseLinks() {
        network.links.links.clear()
        settle(1)
        pass(3_600_000)
        settle(1)
    }

    private fun Node.current(peer: Node) = chat.transportDao().activeRoute(contactId(peer))
    private fun Node.fix(peer: Node) = chat.linkFixDao().fix(contactId(peer))
    private fun Node.result(peer: Node) = fix(peer)?.result?.let(LinkFixResult::valueOf)
    private fun Node.texts(peer: Node) = history(peer).map { it.content }
    private fun Node.contact(peer: Node) = chat.installationDao().contact(contactId(peer))!!

    private suspend fun Node.code(peer: Node): String {
        accepted(runtime.fixes.getCode(contactId(peer)))
        return fix(peer)!!.code!!
    }

    private suspend fun Node.enter(peer: Node, code: String) = accepted(runtime.fixes.enterCode(contactId(peer), code))
    private fun accepted(result: Admission<*>) = assertTrue("$result", result is Admission.Accepted<*>)

    private fun assertFixed(alice: Node, bob: Node) {
        assertEquals(LinkFixResult.Fixed, alice.result(bob))
        assertEquals(LinkFixResult.Fixed, bob.result(alice))
        val link = network.links.links.single()
        for ((node, peer) in listOf(alice to bob, bob to alice)) {
            val route = node.current(peer)!!
            assertEquals(link.id.toString(), route.linkId)
            assertEquals(RouteState.Active, route.status)
            assertEquals(peer.endpoint.toString(), route.remoteEndpoint)
            assertNull(node.runtime.fixes.nextDueMs()?.takeIf { it <= node.now })
        }
    }

    @Test fun aBrokenLinkIsFixedWithoutTouchingTrustAndWaitingMessagesGoOut() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        assertEquals(RouteState.Unavailable, alice.current(bob)!!.status)
        val before = alice.contact(bob) to bob.contact(alice)
        alice.send(bob, "one")
        alice.send(bob, "two")
        bob.send(alice, "three")
        settle(1)
        assertEquals(emptyList<String>(), bob.texts(alice).filter { it == "one" })

        val code = alice.code(bob)
        assertEquals("the same code is shown again", code, alice.code(bob))
        assertNull("nothing changes for a code alone", alice.result(bob))
        bob.enter(alice, " ${code.lowercase().chunked(3).joinToString("-")} ")
        assertNotEquals("not before the other side answered", RouteState.Active, bob.current(alice)!!.status)
        settle()

        assertFixed(alice, bob)
        assertEquals(setOf("one", "two", "three"), bob.texts(alice).toSet())
        assertEquals(setOf("one", "two", "three"), alice.texts(bob).toSet())
        assertEquals("in the order they were written", listOf("one", "two"), bob.texts(alice).filter { it != "three" })
        for ((then, now) in listOf(before.first to alice.contact(bob), before.second to bob.contact(alice))) {
            assertEquals(then.copy(updatedAtMs = now.updatedAtMs), now)
            assertEquals(Trust.Verified, now.trust)
        }
        assertEquals(1, alice.chat.installationDao().activeContacts().size)
    }

    @Test fun aMessageAlreadyTriedOnTheLostLinkGoesOverTheNewOne() = runBlocking<Unit> {
        val (alice, bob) = pair()
        network.links.links.clear()
        alice.submitFailure = TransportFailure.Uncertain
        alice.send(bob, "in between")
        alice.runtime.drain()
        alice.submitFailure = null
        bob.enter(alice, alice.code(bob))
        settle()
        assertFixed(alice, bob)
        pass(60_000)
        settle()
        assertEquals(listOf("in between"), bob.texts(alice))
    }

    @Test fun aLinkTheUserEndedIsFixedToo() = runBlocking<Unit> {
        val (alice, bob) = pair()
        accepted(alice.runtime.lifecycle.disconnect(alice.contactId(bob)))
        settle()
        assertNull(alice.current(bob))
        alice.enter(bob, bob.code(alice))
        settle()
        assertFixed(alice, bob)
        alice.send(bob, "hello again")
        settle()
        assertEquals(listOf("hello again"), bob.texts(alice))
    }

    @Test fun codesThatCannotWorkSaySoAndChangeNothing() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val route = bob.current(alice)
        bob.enter(alice, "WRONG9")
        assertEquals(LinkFixResult.WrongCode, bob.result(alice))
        bob.enter(alice, "?!")
        assertEquals(LinkFixResult.WrongCode, bob.result(alice))
        alice.enter(bob, alice.code(bob))
        assertEquals(LinkFixResult.OwnCode, alice.result(bob))

        val code = alice.code(bob)
        network.links.expireCodes()
        pass(11 * 60_000)
        bob.enter(alice, code)
        assertEquals(LinkFixResult.CodeUsedUp, bob.result(alice))
        pass(3 * 60_000)
        settle()
        assertEquals(LinkFixResult.CodeExpired, alice.result(bob))
        assertNull(alice.fix(bob)!!.code)
        assertEquals(route, bob.current(alice))
        assertTrue(network.links.links.isEmpty())

        // A second attempt after all of that.
        bob.enter(alice, alice.code(bob))
        settle()
        assertFixed(alice, bob)
    }

    @Test fun anotherContactWhoUsesTheCodeIsPutOutAtOnce() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        val carol = node()
        connect(alice, bob)
        connect(alice, carol)
        settle()
        network.links.links.removeAll { bob.endpoint in listOf(it.from, it.to) || carol.endpoint in listOf(it.from, it.to) }
        val routes = listOf(alice.current(bob), alice.current(carol), carol.current(alice))
        // Made for Bob, but Carol gets hold of it and enters it in her chat with Alice.
        carol.enter(alice, alice.code(bob))
        assertEquals(1, network.links.links.size)
        settle()
        assertEquals(LinkFixResult.UsedByOther, alice.result(bob))
        assertTrue(network.links.links.isEmpty())
        pass(60_000)
        settle()
        assertEquals(LinkFixResult.NoAnswer, carol.result(alice))
        assertEquals(routes.map { it!!.linkId }, listOf(alice.current(bob), alice.current(carol), carol.current(alice)).map { it!!.linkId })
        assertNull(alice.result(carol))
    }

    @Test fun aContactWhoWasRefusedOnceCanStillHaveACodeOfTheirOwn() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        val carol = node()
        connect(alice, bob)
        connect(alice, carol)
        settle()
        network.links.links.clear()
        // Carol's packets are refused while a code for Bob is open.
        alice.code(bob)
        alice.runtime.fixes.packetRefused(carol.endpoint, null)
        accepted(alice.runtime.fixes.cancel(alice.contactId(bob)))
        carol.runtime.fixes.enterCode(carol.contactId(alice), alice.code(carol))
        // Alice sees the new link before anything that came over it.
        alice.runtime.fixes.step()
        assertEquals(1, network.links.links.size)
        settle(6)
        assertEquals(LinkFixResult.Fixed, alice.result(carol))
        assertEquals(LinkFixResult.Fixed, carol.result(alice))
    }

    @Test fun aStoppedCodeLinksNobodyAlsoWhenTheAppEndsBeforeTheRest() = stopped(maker = true)

    @Test fun aStoppedEntryLinksNobodyAlsoWhenTheAppEndsBeforeTheRest() = stopped(maker = false)

    private fun stopped(maker: Boolean) = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        bob.enter(alice, alice.code(bob))
        val (one, peer) = if (maker) alice to bob else bob to alice
        assertNull(one.result(peer))
        one.runtime.fixes.stop(one.contactId(peer))
        repeat(8) {
            settle()
            assertEquals(RouteState.Unavailable, one.current(peer)!!.status)
            pass(120_000)
        }
        assertTrue(network.links.links.isEmpty())
    }

    @Test fun aSilentStrangerIsPutOutAfterAWhile() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val stranger = network.links.Client()
        val code = alice.code(bob)
        assertTrue(stranger.redeemLink(code, stranger.endpoint) is TransportResult.Ok)
        settle()
        assertEquals("the contact's app gets some time to speak", 1, network.links.links.size)
        assertNull(alice.result(bob))
        pass(STRANGER_MS + 1)
        settle()
        assertTrue(network.links.links.isEmpty())
        assertEquals(LinkFixResult.UsedByOther, alice.result(bob))
        assertEquals(RouteState.Unavailable, alice.current(bob)!!.status)
        bob.enter(alice, code)
        assertEquals(LinkFixResult.CodeUsedUp, bob.result(alice))
    }

    @Test fun aCodeEnteredInTheWrongChatFixesNothing() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        val carol = node()
        connect(alice, bob)
        connect(alice, carol)
        settle()
        network.links.links.clear()
        val links = nodes.associateWith { node -> node.chat.installationDao().activeContacts().map { node.chat.transportDao().activeRoute(it.id)!!.linkId } }
        // Carol's code, entered in Alice's chat with Bob.
        alice.enter(bob, carol.code(alice))
        settle()
        assertEquals("Carol's app cannot read a question for Bob", LinkFixResult.UsedByOther, carol.result(alice))
        pass(60_000)
        settle()
        assertEquals(LinkFixResult.NoAnswer, alice.result(bob))
        assertTrue(network.links.links.isEmpty())
        assertEquals(links, nodes.associateWith { node -> node.chat.installationDao().activeContacts().map { node.chat.transportDao().activeRoute(it.id)!!.linkId } })
    }

    @Test fun everyStepSurvivesARestart() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val code = alice.code(bob)
        alice.restart()
        // The answer to the redemption is lost, and with it the process.
        bob.redeemFailure = TransportFailure.Uncertain
        bob.redeemCommits = true
        bob.enter(alice, code)
        assertNull(bob.fix(alice)!!.linkId)
        assertEquals(1, network.links.links.size)
        bob.restart()
        pass(10_000)
        bob.runtime.fixes.step()
        assertEquals("the link is found, not made twice", network.links.links.single().id.toString(), bob.fix(alice)!!.linkId)
        bob.restart()
        // Alice's app has taken the question and dies before it answers.
        alice.submitFailure = TransportFailure.Temporary
        alice.runtime.receive(0)
        alice.runtime.fixes.step()
        assertNull(alice.result(bob))
        assertNotEquals(RouteState.Active, alice.current(bob)!!.status)
        alice.submitFailure = null
        alice.restart()
        alice.runtime.fixes.step()
        assertEquals(LinkFixResult.Fixed, alice.result(bob))
        alice.restart()
        bob.restart()
        settle()
        assertFixed(alice, bob)
    }

    @Test fun aLostAnswerIsGivenAgain() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        bob.enter(alice, alice.code(bob))
        alice.runtime.receive(0)
        alice.runtime.fixes.step()
        assertEquals(LinkFixResult.Fixed, alice.result(bob))
        val link = alice.current(bob)!!.linkId
        synchronized(network) { network.inboxes.getValue(bob.endpoint).clear() }
        settle()
        assertNull(bob.result(alice))
        pass(10_000)
        settle()
        assertFixed(alice, bob)
        assertEquals("the link and its row stay", link, alice.current(bob)!!.linkId)
    }

    @Test fun withoutAnAnswerTheLinkGoesAndTheContactStays() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val before = bob.current(alice)
        bob.enter(alice, alice.code(bob))
        // Alice's app never runs again in time.
        repeat(12) {
            bob.now += 60_000
            bob.runtime.sync()
        }
        assertEquals(LinkFixResult.NoAnswer, bob.result(alice))
        bob.runtime.sync()
        assertTrue("the link made for it is revoked", network.links.links.isEmpty())
        assertEquals(before, bob.current(alice))
        assertFalse("nothing is left to do", (bob.runtime.fixes.nextDueMs() ?: Long.MAX_VALUE) < Long.MAX_VALUE)

        alice.now = bob.now
        settle()
        assertNotEquals("the late answer activates nothing", RouteState.Active, bob.current(alice)!!.status)
    }

    @Test fun aQuestionOrAnswerFromElsewhereIsRefused() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val relationship = bob.contact(alice).relationshipId!!
        val code = alice.code(bob)
        bob.enter(alice, code)
        val link = network.links.links.single()
        val question = synchronized(network) { network.inboxes.getValue(alice.endpoint).last().packet }
        synchronized(network) { network.inboxes.getValue(alice.endpoint).clear() }

        val random = "ab".repeat(32)
        fun challenge(id: UUID = link.id, from: UUID = bob.endpoint, to: UUID = alice.endpoint) =
            LinkCheck(LinkCheck.Kind.Challenge, random, id, from, to)
        suspend fun offer(check: LinkCheck, from: UUID = bob.endpoint) {
            val sealed = bob.party.e2ee.seal(us.voidpoint.arqs.e2ee.RelationshipId.fromHex(relationship), check.encode())
            synchronized(network) {
                network.inboxes.getValue(alice.endpoint) += us.voidpoint.arqs.chat.core.ports.Delivery(
                    UUID.randomUUID(),
                    us.voidpoint.arqs.chat.core.outbound.sealedPacket(from, alice.endpoint, 60, sealed.envelopeBytes()),
                )
            }
            alice.runtime.receive(0)
            alice.runtime.fixes.step()
        }
        // Sent on from another end, naming other ends, or for a link the server does not have.
        offer(challenge(), from = UUID.randomUUID())
        assertNull(alice.fix(bob)!!.peerLinkId)
        offer(challenge(from = UUID.randomUUID()))
        offer(challenge(to = UUID.randomUUID()))
        assertNull(alice.fix(bob)!!.peerLinkId)
        offer(challenge(id = UUID.randomUUID()))
        assertNull(alice.fix(bob)!!.peerLinkId)
        // Answers to questions that were never asked.
        offer(LinkCheck(LinkCheck.Kind.Response, random, link.id, alice.endpoint, bob.endpoint))
        assertNotEquals(RouteState.Active, alice.current(bob)!!.status)
        assertNull(alice.result(bob))

        // The real one still works, and played again it does nothing.
        synchronized(network) { network.inboxes.getValue(alice.endpoint) += us.voidpoint.arqs.chat.core.ports.Delivery(UUID.randomUUID(), question) }
        settle()
        assertFixed(alice, bob)
        val row = alice.fix(bob)
        synchronized(network) { network.inboxes.getValue(alice.endpoint) += us.voidpoint.arqs.chat.core.ports.Delivery(UUID.randomUUID(), question) }
        settle()
        assertEquals(row, alice.fix(bob))
        assertTrue(alice.texts(bob).isEmpty() && bob.texts(alice).isEmpty())
    }

    @Test fun withoutAnOpenCodeAQuestionIsRefused() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        // An ordinary code that Alice's app did not make for Bob.
        val code = (alice.transport.requestLink(alice.endpoint) as TransportResult.Ok).value.code
        bob.enter(alice, code)
        settle()
        assertNull(alice.fix(bob))
        assertNotEquals(RouteState.Active, alice.current(bob)!!.status)
        assertNull(bob.result(alice))
    }

    @Test fun aLinkTheServerStillHasIsCheckedInstead() = runBlocking<Unit> {
        val (alice, bob) = pair()
        val link = network.links.links.first()
        network.links.links.retainAll { it === link }
        // Alice's app has lost the link; the server and Bob still have it.
        alice.chat.supportDatabase().execSQL("DELETE FROM route")
        bob.enter(alice, alice.code(bob))
        settle()
        assertFixed(alice, bob)
        assertEquals(link, network.links.links.single())
    }

    @Test fun bothMayMakeACodeAndEnterTheOther() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val first = alice.code(bob)
        val second = bob.code(alice)
        bob.enter(alice, first)
        alice.enter(bob, second)
        settle()
        assertFixed(alice, bob)
        pass(15 * 60_000)
        settle()
        assertFixed(alice, bob)
        for ((node, peer) in listOf(alice to bob, bob to alice)) assertNull(node.fix(peer)!!.entered)
    }

    @Test fun onlyATrustedUnblockedContactCanBeFixed() = runBlocking<Unit> {
        val (alice, bob) = pair()
        val open = alice.code(bob)
        accepted(alice.runtime.lifecycle.setBlocked(alice.contactId(bob), true))
        for (result in listOf(alice.runtime.fixes.getCode(alice.contactId(bob)), alice.runtime.fixes.enterCode(alice.contactId(bob), "ABC123"))) {
            assertEquals(ErrorCode.ReplacementRequired, (result as Admission.Rejected).error.code)
        }
        settle()
        bob.enter(alice, open)
        settle()
        assertNull("a block also ends an open code", alice.current(bob))
        assertTrue("and what was made with it", network.links.links.isEmpty())
    }

    @Test fun aCancelledCodeIsWorthNothing() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val before = alice.current(bob)
        val code = alice.code(bob)
        accepted(alice.runtime.fixes.cancel(alice.contactId(bob)))
        bob.enter(alice, code)
        settle()
        assertTrue(network.links.links.isEmpty())
        assertEquals(before, alice.current(bob))
        assertNull(alice.result(bob))
        accepted(bob.runtime.fixes.cancel(bob.contactId(alice)))
        assertNull(bob.fix(alice)!!.entered)
    }

    @Test fun pairingLeavesTheLinkOfAFixAloneAndTheOtherWayRound() = runBlocking<Unit> {
        val (alice, bob) = pair()
        loseLinks()
        val invitation = (alice.runtime.pairing().startPairing(PairingMode.Combined) as PairingResult.Ok).session
        alice.runtime.pairing().prepareRouteOffer(invitation.id)
        bob.enter(alice, alice.code(bob))
        // Its cleanup finds a link that came after its own code.
        alice.runtime.pairing().cancelPairing(invitation.id)
        alice.runtime.pairing().retryCleanup(invitation.id)
        assertEquals(1, network.links.links.size)
        settle()
        assertFixed(alice, bob)
        pass(15 * 60_000)
        settle()
        assertFixed(alice, bob)
        assertNotNull(alice.current(bob))
    }

    @Test fun aGroupMessageWaitsForTheFixedLink() = runBlocking<Unit> {
        val alice = node(groups = true)
        val bob = node(groups = true)
        val carol = node(groups = true)
        connect(alice, bob)
        connect(alice, carol)
        connect(bob, carol)
        settle()
        accepted(alice.runtime.groupChats.create(alice.identity, UUID.randomUUID(), listOf(bob, carol).map { alice.contactId(it) }, "Trip"))
        settle()
        for (node in listOf(bob, carol)) {
            accepted(node.runtime.groupChats.accept(node.identity, node.runtime.groupChats.views(node.identity).single().conversation.value.toString()))
        }
        settle(6)
        network.links.links.removeAll { setOf(it.from, it.to) == setOf(alice.endpoint, bob.endpoint) }
        settle(1)
        pass(3_600_000)
        settle(1)
        val group = alice.runtime.groupChats.views(alice.identity).single().conversation
        accepted(alice.runtime.groupChats.messages.send(alice.identity, us.voidpoint.arqs.chat.contract.SendText(UUID.randomUUID(), group, "to all", null)))
        settle()
        fun Node.got() = chat.messageDao().history(runtime.groupChats.views(identity).single().conversation.value.toString()).map { it.content }
        assertEquals(listOf("to all"), carol.got())
        assertEquals(emptyList<String>(), bob.got())
        bob.enter(alice, alice.code(bob))
        settle(6)
        assertEquals(LinkFixResult.Fixed, alice.result(bob))
        assertEquals(listOf("to all"), bob.got())
    }
}
