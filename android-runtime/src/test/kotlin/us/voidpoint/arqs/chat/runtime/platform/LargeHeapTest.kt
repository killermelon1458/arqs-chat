package us.voidpoint.arqs.chat.runtime.platform

import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** Messages keep moving, whatever the device; a tablet's larger heap stopped them in 0.10.0 to 0.11.3. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
class LargeHeapTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    @Test fun textGoesBothWaysWhateverTheHeap() = runBlocking {
        for (megabytes in listOf(96L, 256L, 512L, 1024L, 4096L)) {
            val alice = Node(network, heap = megabytes shl 20).also { nodes += it }
            val bob = Node(network, heap = 256L shl 20).also { nodes += it }
            connect(alice, bob)
            alice.send(bob, "from the tablet")
            bob.send(alice, "from the phone")
            repeat(3) {
                alice.runtime.sync()
                bob.runtime.sync()
            }
            assertEquals("$megabytes MiB heap, sent", 2, bob.history(alice).size)
            assertEquals("$megabytes MiB heap, received", 2, alice.history(bob).size)
        }
    }

    private fun pair(): Pair<Node, Node> {
        val alice = Node(network).also { nodes += it }
        val bob = Node(network).also { nodes += it }
        connect(alice, bob)
        return alice to bob
    }

    @Test fun textDoesNotWaitForStuckUpkeep() = runBlocking {
        val (alice, bob) = pair()
        val stuck = CompletableDeferred<Unit>()
        alice.listGate = stuck
        alice.runtime.start()
        alice.send(bob, "now")
        alice.runtime.onLocalChange()
        withTimeout(10_000) { while (alice.submitted.isEmpty()) delay(10) }
        stuck.complete(Unit)
        Unit
    }

    @Test fun aBadPacketDoesNotBlockTheNext() = runBlocking {
        val (alice, bob) = pair()
        network.inboxes.getOrPut(bob.endpoint) { mutableListOf() } +=
            Delivery(UUID.randomUUID(), CarrierPacket(UUID.randomUUID(), alice.endpoint, bob.endpoint, 1, "%%%", emptyMap(), 60))
        alice.send(bob, "after the bad one")
        alice.runtime.sync()
        bob.runtime.sync()
        assertEquals(1, bob.history(alice).size)
        Unit
    }

    @Test fun failuresAreSaidAndClearedWhenItWorksAgain() = runBlocking {
        val (alice, bob) = pair()
        assertTrue(alice.runtime.checkConnection().toString(), alice.runtime.checkConnection().first)
        alice.submitFailure = TransportFailure.Unauthorized
        repeat(3) {
            alice.send(bob, "refused $it")
            alice.runtime.drain()
        }
        val fault = alice.runtime.health.current()
        assertEquals(RuntimeHealth.Area.Sending, fault?.area)
        assertTrue(fault!!.reason, "Unauthorized" in fault.reason && "refused 0" !in fault.reason)
        alice.submitFailure = null
        alice.send(bob, "taken")
        alice.runtime.drain()
        assertNull(alice.runtime.health.current())
        assertNotNull(alice.runtime.health.lastSentAtMs)
        assertEquals(RuntimeHealth.Area.Sending, alice.runtime.health.lastFault?.area)

        alice.listFailure = TransportFailure.Unauthorized
        assertFalse(alice.runtime.checkConnection().first)
    }
}

