package us.voidpoint.arqs.chat.runtime.links

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.pairing.FakeRelay
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** Disconnect while the server is redeeming a Fix link code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastDisconnectRedeemTest {
    private val network = Network().apply { needsLink = true }
    private val nodes = mutableListOf<Node>()
    private fun node() = Node(network).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun Node.fix(peer: Node) = chat.linkFixDao().fix(contactId(peer))
    private val Node.relay
        get() = Node::class.java.getDeclaredField("client").apply { isAccessible = true }.get(this) as FakeRelay.Client

    private fun pass(ms: Long) {
        nodes.forEach {
            it.now += ms
            it.party.clock.nowMillis += ms
        }
        network.links.codeExpiresAt = { nodes.first().now / 1000 + 600 }
    }

    private suspend fun broken(): Pair<Node, Node> {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        repeat(4) { nodes.forEach { it.runtime.sync() } }
        network.links.links.clear()
        nodes.forEach { it.runtime.sync() }
        pass(3_600_000)
        nodes.forEach { it.runtime.sync() }
        return alice to bob
    }

    /** What the Disconnect command does, begun while Bob's redemption is with the server. */
    private suspend fun disconnectDuringRedemption(alice: Node, bob: Node) {
        assertTrue(alice.runtime.fixes.getCode(alice.contactId(bob)) is Admission.Accepted<*>)
        val contact = bob.contactId(alice)
        val scope = CoroutineScope(Dispatchers.IO)
        var rest: Deferred<Admission<*>>? = null
        bob.relay.onRedeem = {
            bob.relay.onRedeem = {}
            bob.runtime.fixes.stop(contact)
            assertTrue(runBlocking { bob.runtime.lifecycle.disconnect(contact) } is Admission.Accepted<*>)
            rest = scope.async { bob.runtime.fixes.cancel(contact) }
        }
        bob.runtime.fixes.enterCode(contact, alice.fix(bob)!!.code!!)
        assertNotNull("the redemption was reached", rest)
        rest!!.await()
    }

    @Test fun anAnswerThatArrivesAfterDisconnectNeitherCrashesNorLeavesALink() = runBlocking<Unit> {
        val (alice, bob) = broken()
        disconnectDuringRedemption(alice, bob)
        repeat(3) { bob.runtime.sync() }
        assertTrue("revoked by the side that disconnected alone", network.links.links.isEmpty())
        assertNull(bob.chat.transportDao().activeRoute(bob.contactId(alice)))
        assertNull(bob.fix(alice)!!.entered)
    }

    @Test fun aLostAnswerIsPutRight() = runBlocking<Unit> {
        val (alice, bob) = broken()
        bob.redeemFailure = TransportFailure.Uncertain
        bob.redeemCommits = true
        disconnectDuringRedemption(alice, bob)
        repeat(4) {
            nodes.forEach { it.runtime.sync() }
            pass(60_000)
        }
        assertTrue(network.links.links.isEmpty())
        assertNull(bob.fix(alice)?.entered)
    }

    /** Failed on 0.37.1: nobody remembered the link when the code's maker is away until it runs out. */
    @Test fun aLostAnswerLeavesNoLinkWhileTheOtherSideIsAway() = runBlocking<Unit> {
        val (alice, bob) = broken()
        bob.redeemFailure = TransportFailure.Uncertain
        bob.redeemCommits = true
        disconnectDuringRedemption(alice, bob)
        assertEquals(1, network.links.links.size)
        repeat(15) {
            bob.runtime.sync()
            pass(60_000)
        }
        repeat(4) {
            nodes.forEach { it.runtime.sync() }
            pass(3_600_000)
        }
        assertEquals("links left on the server", 0, network.links.links.size)
    }

    /** Nobody waits for such a link, so an unreachable server must not keep waking the phone for it. */
    @Test fun anUnreachableServerIsAskedRarelyAboutALeftLink() = runBlocking<Unit> {
        val (alice, bob) = broken()
        bob.redeemFailure = TransportFailure.Uncertain
        bob.redeemCommits = true
        disconnectDuringRedemption(alice, bob)
        bob.listFailure = TransportFailure.Temporary
        bob.runtime.fixes.step()
        assertTrue(bob.runtime.fixes.nextDueMs()!! - bob.now >= 10 * 60_000)
        bob.listFailure = null
        pass(20 * 60_000)
        repeat(3) { bob.runtime.sync() }
        assertTrue(network.links.links.isEmpty())
        assertNull(bob.runtime.fixes.nextDueMs())
    }
}
