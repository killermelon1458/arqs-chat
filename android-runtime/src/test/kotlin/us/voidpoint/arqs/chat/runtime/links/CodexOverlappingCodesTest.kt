package us.voidpoint.arqs.chat.runtime.links

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.LinkFixResult
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CodexOverlappingCodesTest {
    @Test fun oneStrangerMustNotRetireAnotherContactsUnusedCode() = runBlocking {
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
            val second = code(carol)
            stranger.runtime.fixes.enterCode(stranger.contactId(alice), first)
            repeat(4) { nodes.forEach { it.runtime.sync() } }
            assertTrue(network.links.links.isEmpty())
            carol.runtime.fixes.enterCode(carol.contactId(alice), second)
            repeat(4) { nodes.forEach { it.runtime.sync() } }
            assertEquals(LinkFixResult.Fixed.name, alice.chat.linkFixDao().fix(alice.contactId(carol))?.result)
        } finally {
            nodes.forEach {
                it.runtime.shutdown()
                it.close()
            }
        }
    }
}
