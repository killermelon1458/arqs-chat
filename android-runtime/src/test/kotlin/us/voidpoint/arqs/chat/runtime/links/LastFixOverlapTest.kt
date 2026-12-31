package us.voidpoint.arqs.chat.runtime.links

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/** Fix link beside what a pairing or a Disconnect left behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastFixOverlapTest {
    private val network = Network().apply { needsLink = true }
    private val nodes = mutableListOf<Node>()
    private fun node() = Node(network).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private suspend fun settle(rounds: Int) = repeat(rounds) {
        nodes.forEach { it.runtime.sync() }
        nodes.forEach {
            it.now += 5_000
            it.party.clock.nowMillis += 5_000
        }
    }

    private fun Node.only() = chat.installationDao().activeContacts().single().id
    private fun Node.export(id: SessionId) =
        (runtime.pairing().exportPairing(id) as Admission.Accepted<PairingBytes>).value

    /** Failed on 0.37.1: the cleanup of the abandoned pairing removes the link that Fix link has just made. */
    @Test fun theCleanupOfAnAbandonedPairingLinkLeavesFixLinkAlone() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        val invitation = alice.runtime.pairing().startPairing(PairingMode.Combined).ok()
        alice.runtime.pairing().prepareRouteOffer(invitation.id).ok()
        val imported = bob.runtime.pairing().importPairing(alice.export(invitation.id), PairingSource.Paste).ok()
        bob.runtime.pairing().approvePairing(imported.id, imported.review!!, null).ok()
        val response = alice.runtime.pairing().importPairing(bob.export(imported.id), PairingSource.Paste).ok()
        alice.runtime.pairing().approvePairing(response.id, response.review!!, null).ok()
        alice.runtime.pairing().publishContact(response.id)
        bob.runtime.pairing().publishContact(imported.id)
        // The link never came about, and both go on without it.
        alice.runtime.pairing().keepIdentityOnly(response.id).ok()
        bob.runtime.pairing().keepIdentityOnly(imported.id).ok()

        val made = alice.runtime.fixes.getCode(alice.only())
        assertTrue("$made", made is Admission.Accepted<*>)
        bob.runtime.fixes.enterCode(bob.only(), alice.chat.linkFixDao().fix(alice.only())!!.code!!)
        assertEquals("the fix has its link", 1, network.links.links.size)
        // Alice's upkeep, before her app has read Bob's question.
        alice.runtime.pairing().retryCleanup(response.id)
        assertEquals("the link of the fix", 1, network.links.links.size)
    }

    /** Passes on 0.37.1. */
    @Test fun aFileThatWaitedAtDisconnectIsOfferedAfterFixLink() = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        settle(3)
        alice.submitFailure = TransportFailure.Temporary
        val source = File.createTempFile("last", ".bin").apply { writeBytes(ByteArray(600_000) { it.toByte() }); deleteOnExit() }
        val id = UUID.randomUUID()
        val sent = alice.runtime.transfers.send(alice.conversationId(bob), id, "a.jpg", "image/jpeg", source) { null }
        assertTrue("$sent", sent is Admission.Accepted)
        alice.runtime.drain()
        assertTrue(alice.runtime.lifecycle.disconnect(alice.contactId(bob)) is Admission.Accepted<*>)
        alice.submitFailure = null
        settle(3)
        assertTrue(bob.runtime.fixes.getCode(bob.contactId(alice)) is Admission.Accepted<*>)
        alice.runtime.fixes.enterCode(alice.contactId(bob), bob.chat.linkFixDao().fix(bob.contactId(alice))!!.code!!)
        settle(8)
        assertEquals("Fixed", alice.chat.linkFixDao().fix(alice.contactId(bob))!!.result)
        fun offered() = bob.chat.transferDao().byId("$id").singleOrNull()?.state
        val before = offered()
        alice.restart()
        settle(4)
        assertEquals("offered in the same process, as after a restart", offered(), before)
    }
}
