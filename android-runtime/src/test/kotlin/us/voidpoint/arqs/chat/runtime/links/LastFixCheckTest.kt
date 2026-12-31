package us.voidpoint.arqs.chat.runtime.links

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.pairing.ok
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** What the fixes of the last review must not do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastFixCheckTest {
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
    private fun Node.only() = chat.installationDao().activeContacts().single().id
    private fun Node.export(id: SessionId) =
        (runtime.pairing().exportPairing(id) as Admission.Accepted<PairingBytes>).value

    private fun pass(ms: Long) {
        nodes.forEach {
            it.now += ms
            it.party.clock.nowMillis += ms
        }
        network.links.codeExpiresAt = { nodes.first().now / 1000 + 600 }
    }

    /** Fails on 0.37.3, passes on 0.37.1. Bob's answers from the server are lost for two contacts; he gives up the one whose code was never used. */
    @Test fun givingUpOneContactLeavesTheLinkOfAnother() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        val carol = node()
        connect(alice, bob)
        connect(carol, bob)
        repeat(4) { nodes.forEach { it.runtime.sync() } }
        network.links.links.clear()
        nodes.forEach { it.runtime.sync() }
        pass(3_600_000)
        nodes.forEach { it.runtime.sync() }
        assertTrue(alice.runtime.fixes.getCode(alice.contactId(bob)) is Admission.Accepted<*>)
        assertTrue(carol.runtime.fixes.getCode(carol.contactId(bob)) is Admission.Accepted<*>)
        bob.redeemFailure = TransportFailure.Uncertain
        bob.redeemCommits = false
        bob.runtime.fixes.enterCode(bob.contactId(alice), alice.fix(bob)!!.code!!)
        bob.redeemCommits = true
        bob.runtime.fixes.enterCode(bob.contactId(carol), carol.fix(bob)!!.code!!)
        assertEquals("Carol's link was made", 1, network.links.links.size)
        assertNull("and Bob does not know it", bob.fix(carol)!!.linkId)
        bob.runtime.fixes.cancel(bob.contactId(alice))
        bob.redeemFailure = null
        repeat(8) {
            nodes.forEach { it.runtime.sync() }
            pass(10_000)
        }
        assertEquals("Fixed", bob.fix(carol)!!.result)
        assertEquals("Carol's link", 1, network.links.links.size)
    }

    /** Neither the cleanup of the abandoned pairing nor the fix may wait for the other for good. */
    @Test fun anAbandonedPairingAndFixLinkDoNotWaitForEachOtherForGood() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        pass(0)
        val invitation = alice.runtime.pairing().startPairing(PairingMode.Combined).ok()
        alice.runtime.pairing().prepareRouteOffer(invitation.id).ok()
        val imported = bob.runtime.pairing().importPairing(alice.export(invitation.id), PairingSource.Paste).ok()
        bob.runtime.pairing().approvePairing(imported.id, imported.review!!, null).ok()
        val response = alice.runtime.pairing().importPairing(bob.export(imported.id), PairingSource.Paste).ok()
        alice.runtime.pairing().approvePairing(response.id, response.review!!, null).ok()
        alice.runtime.pairing().publishContact(response.id)
        bob.runtime.pairing().publishContact(imported.id)
        alice.runtime.pairing().keepIdentityOnly(response.id).ok()
        bob.runtime.pairing().keepIdentityOnly(imported.id).ok()

        fun result() = bob.chat.linkFixDao().fix(bob.only())?.result
        suspend fun attempt(minutes: Int) {
            assertTrue(alice.runtime.fixes.getCode(alice.only()) is Admission.Accepted<*>)
            bob.runtime.fixes.enterCode(bob.only(), alice.chat.linkFixDao().fix(alice.only())!!.code!!)
            repeat(minutes * 6) {
                nodes.forEach { it.runtime.sync() }
                alice.runtime.pairing().retryCleanup(response.id)
                if (result() != null) return
                pass(10_000)
            }
        }
        // While the code of the pairing's offer counts, Alice does not answer over a link that might be its own.
        attempt(20)
        repeat(30) {
            nodes.forEach { it.runtime.sync() }
            alice.runtime.pairing().retryCleanup(response.id)
            pass(60_000)
        }
        if (result() != "Fixed") attempt(20)
        assertEquals("Fixed", result())
        assertEquals(1, network.links.links.size)
        assertFalse(alice.runtime.pairing().retryCleanup(response.id).ok().linkCleanupPending)
    }
}
