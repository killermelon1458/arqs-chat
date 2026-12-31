package us.voidpoint.arqs.chat.runtime.files

import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.Evidence

/** Upkeep between the end of a download and the moment its message names the file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class LastFinishedFileTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node() = Node(network).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun Node.state(id: UUID) = chat.transferDao().byId("$id").singleOrNull()?.state
    private fun Node.name(peer: Node, id: UUID) = chat.fileDao().file(identity, peer.identity, "$id")!!.localName

    /** Failed on 0.37.1: upkeep ran before the history entry had the file's name. */
    @Test fun aNetworkChangeAsTheFileCompletesKeepsIt() = kept { it.runtime.networkChanged() }

    /** Failed on 0.37.1. */
    @Test fun aRestartAsTheFileCompletesKeepsIt() = kept(gap = true) {
        // The same stored state as a process that ended right after the transfer was marked Done.
        it.runtime.transfers.networkChanged()
        if (it.chat.transferDao().all().single().state == "Done") {
            val row = it.chat.fileDao().byMessageId(it.chat.transferDao().all().single().transferId).single()
            it.chat.fileDao().save(row.copy(localName = null))
            it.restart()
        }
    }

    private fun kept(gap: Boolean = false, moment: suspend (Node) -> Unit) = runBlocking<Unit> {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        repeat(2) { nodes.forEach { it.runtime.sync() } }
        val bytes = Random(1).nextBytes(3_000_000)
        val source = File.createTempFile("last", ".bin").apply { writeBytes(bytes); deleteOnExit() }
        val id = UUID.randomUUID()
        val sent = alice.runtime.transfers.send(alice.conversationId(bob), id, "a.jpg", "image/jpeg", source) { null }
        assertTrue("$sent", sent is Admission.Accepted)
        repeat(10) { if (bob.state(id) != "Offered") nodes.forEach { it.runtime.sync() } }
        assertTrue(bob.runtime.transfers.download(bob.conversationId(alice), id) is Admission.Accepted)
        // Bob's app in the foreground, step by step; its transfer step looks at the state once a second.
        var rounds = 0
        while (bob.state(id) != "Done" && rounds++ < 200) {
            alice.now += 1_000
            alice.runtime.sync()
            bob.runtime.drain()
            bob.runtime.receive(0)
            bob.runtime.pumpTransfers()
            if (bob.state(id) != "Done") moment(bob)
        }
        assertEquals("Done", bob.state(id))
        if (gap) assertNull("the gap was met", bob.name(alice, id))
        bob.runtime.maintain()
        repeat(6) {
            nodes.forEach { node -> node.now += 2_000 }
            nodes.forEach { node -> node.runtime.sync() }
        }
        val told = alice.history(bob).single { it.messageId == "$id" }.evidence
        assertEquals("the sender is told that it arrived", Evidence.PeerAccepted, told)
        val stored = bob.runtime.files.file(bob.name(alice, id)!!)
        assertTrue("the received file is gone, although the sender reads $told", stored != null)
        assertArrayEquals(bytes, stored!!.readBytes())
    }
}
