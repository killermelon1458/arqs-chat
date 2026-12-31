package us.voidpoint.arqs.chat.runtime.links

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** Written against 0.36.2 (cf8b332), where a stranger's use no longer closes one of several open codes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewOverlappingCodesTest {
    @Test fun aCodeThatAStrangerUsedUpIsNotGivenOutAgain() = runBlocking {
        val network = Network().apply { needsLink = true }
        val alice = Node(network)
        val bob = Node(network)
        val carol = Node(network)
        val stranger = Node(network)
        val nodes = listOf(alice, bob, carol, stranger)
        try {
            connect(alice, bob)
            connect(alice, carol)
            connect(alice, stranger)
            repeat(4) { nodes.forEach { it.runtime.sync() } }
            network.links.links.clear()
            suspend fun code(peer: Node): String {
                val id = alice.contactId(peer)
                assertTrue(alice.runtime.fixes.getCode(id) is Admission.Accepted<*>)
                return alice.chat.linkFixDao().fix(id)!!.code!!
            }
            val first = code(bob)
            code(carol)
            stranger.runtime.fixes.enterCode(stranger.contactId(alice), first)
            repeat(4) { nodes.forEach { it.runtime.sync() } }
            assertTrue("the stranger's link was removed", network.links.links.isEmpty())
            // Bob reports that the code does not work, and Alice asks for another.
            assertNotEquals("a code that works", first, code(bob))
        } finally {
            nodes.forEach {
                it.runtime.shutdown()
                it.close()
            }
        }
    }
}
