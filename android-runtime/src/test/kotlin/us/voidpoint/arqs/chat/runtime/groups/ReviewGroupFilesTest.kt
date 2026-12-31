package us.voidpoint.arqs.chat.runtime.groups

import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.core.limits.LimitValues
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus

/** Reproductions of findings of the review before release 1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ReviewGroupFilesTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private suspend fun settle(rounds: Int = 4) = repeat(rounds) {
        nodes.forEach { it.now += 1_000 }
        nodes.forEach { it.runtime.sync() }
    }

    private suspend fun until(rounds: Int = 80, done: () -> Boolean): Boolean {
        repeat(rounds) {
            if (done()) return true
            settle(1)
        }
        return done()
    }

    private suspend fun active(): Triple<Node, Node, Node> {
        repeat(3) { nodes += Node(network, CHAT_FEATURES, groups = true, groupFiles = true) }
        val (a, b, c) = nodes
        connect(a, b)
        connect(a, c)
        connect(b, c)
        settle()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip")
        settle()
        listOf(b, c).forEach { it.runtime.groupChats.accept(it.identity, it.conversation().toString()) }
        settle()
        nodes.forEach { it.limitStore.save(LimitValues(packetBytes = 64 * 1024L)) }
        return Triple(a, b, c)
    }

    private fun Node.conversation(): UUID = runtime.groupChats.views(identity).single().conversation.value
    private fun Node.share(bytes: ByteArray, id: UUID = UUID.randomUUID()): UUID {
        val source = File.createTempFile("group", ".bin").apply { writeBytes(bytes); deleteOnExit() }
        val result = runtime.transfers.sendToGroup(conversation(), id, "data.bin", "application/octet-stream", source) { null }
        assertTrue("$result", result is Admission.Accepted<*>)
        return id
    }
    private fun Node.offered(id: UUID, sender: Node) = chat.fileDao().file(identity, sender.identity, "$id") != null
    private fun Node.stored(id: UUID, sender: Node) =
        chat.fileDao().file(identity, sender.identity, "$id")?.localName?.let { runtime.files.file(it)!!.readBytes() }

    private fun Node.loseLink(peer: Node) {
        val route = chat.transportDao().activeRoute(contactId(peer))!!
        chat.transportDao().updateRoute(route.copy(status = RouteState.Unavailable))
        network.links.links.removeAll { "${it.id}" == route.linkId }
    }

    /** Both asked for a large file; whichever is next in line then loses the link with the sender. */
    @Test
    fun aMemberWithoutALinkDoesNotKeepALargeFileFromTheOther() = largeFileWithOneLinkLost(firstInLine = true)

    /** The same with the other of the two, to show that nothing else in the test holds the file up. */
    @Test
    fun aMemberLaterInLineWithoutALinkHoldsUpNobody() = largeFileWithOneLinkLost(firstInLine = false)

    private fun largeFileWithOneLinkLost(firstInLine: Boolean) = runBlocking {
        val (a, b, c) = active()
        val bytes = Random(1).nextBytes(6_000_000)
        val id = a.share(bytes)
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, true))
        assertTrue(until { b.offered(id, a) && c.offered(id, a) })
        listOf(b, c).forEach { it.runtime.transfers.download(it.conversation(), id) }
        assertTrue(until { a.chat.groupDao().askedFor(a.identity).size == 2 })
        // Resumed together, they go by their identity.
        val (lost, other) = listOf(b, c).sortedBy { it.identity }.let { if (firstInLine) it else it.reversed() }
        a.loseLink(lost)
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, false))
        assertEquals((if (firstInLine) lost else other).identity, a.chat.groupDao().askedFor(a.identity).first().member)
        assertTrue("the member with a link gets the file", until(400) { other.stored(id, a) != null })
        assertArrayEquals(bytes, other.stored(id, a))
    }

    /**
     * Every member knows the message ID of a file. One of them (c) offers something else under it to b
     * before the real offer gets there. The real sender must at least not wait for b for ever.
     */
    @Test
    fun aMemberCannotSilentlyKeepAnothersFileFromSomeone() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(Random(2).nextBytes(200_000))
        val offer = ChatContent.FileOffer(
            UUID.randomUUID(), "other.bin", "application/octet-stream", 100_000,
            ChatContent.GroupFile(b.chat.groupDao().groups(b.identity).single().groupId, id),
        )
        val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(b.now), offer)
        val bytes = (createChatCodec().encode(event, CodecLimits(131_072, 4)) as CodecResult.Value).value
        b.chat.inTransaction { b.runtime.groupChats.receive(b.identity, c.identity, event, bytes, "${event.id}") }
        settle(100)
        assertTrue(c.offered(id, a))
        val copy = a.chat.groupDao().delivery(b.identity, "$id")!!
        assertTrue(
            "b has the file of a, or a is told that b does not take it (still ${copy.sendStatus})",
            b.offered(id, a) || copy.sendStatus != SendStatus.Sending,
        )
    }

    /** The one being served loses the link: the other goes on, and the first gets the rest once it is back. */
    @Test
    fun aLinkLostWhileBeingServedPassesTheTurnAndResumesWhenItReturns() = runBlocking {
        val (a, b, c) = active()
        val bytes = Random(3).nextBytes(6_000_000)
        val id = a.share(bytes)
        assertTrue(until { b.offered(id, a) && c.offered(id, a) })
        b.runtime.transfers.download(b.conversation(), id)
        fun record(peer: Node) = a.chat.transferDao().transfer(
            a.chat.installationDao().contact(a.contactId(peer))!!.relationshipId!!,
            a.chat.groupDao().delivery(peer.identity, "$id")!!.transferId!!,
        )!!
        assertTrue(until { record(b).state == "Active" && record(b).chunkSends > 0 })
        c.runtime.transfers.download(c.conversation(), id)
        assertTrue(until { a.chat.groupDao().delivery(c.identity, "$id")!!.acceptedFrame != null })
        val route = a.chat.transportDao().activeRoute(a.contactId(b))!!
        assertTrue("b is not done yet", b.stored(id, a) == null && record(c).state == "Offered")
        a.loseLink(b)
        assertTrue("c gets it meanwhile", until(400) { c.stored(id, a) != null })
        assertEquals(null, b.stored(id, a))
        a.chat.transportDao().updateRoute(route)
        network.links.links += RouteLink(UUID.fromString(route.linkId), a.endpoint, b.endpoint, true)
        assertTrue("b gets it afterwards", until(600) { b.stored(id, a) != null })
        assertArrayEquals(bytes, b.stored(id, a))
        assertArrayEquals(bytes, c.stored(id, a))
    }

    /** An offer under the ID of a file that is on its way is refused, and only that offer. */
    @Test
    fun aLateOfferUnderATakenIdEndsNothingOfAnyoneElse() = runBlocking {
        val (a, b, c) = active()
        val bytes = Random(4).nextBytes(900_000)
        val id = a.share(bytes)
        assertTrue(until { b.offered(id, a) })
        val group = ChatContent.GroupFile(b.chat.groupDao().groups(b.identity).single().groupId, id)
        val real = a.chat.groupDao().delivery(b.identity, "$id")!!.transferId!!
        val context = b.chat.installationDao().contact(b.contactId(c))!!.relationshipId!!
        // Once under an ID of its own and once under that of the real transfer, each of them repeatedly.
        for (transfer in listOf(UUID.randomUUID(), UUID.fromString(real))) repeat(5) {
            b.runtime.transfers.offered(context, transfer, 100_000, group)
        }
        val cancels = b.chat.outboxDao().outboxFor(c.identity, "Control").count { "cancel:" in it.dedupeKey }
        assertTrue(b.chat.outboxDao().outboxFor(a.identity, "Control").none { "cancel:" in it.dedupeKey })
        assertEquals("one answer for each offer, however often it comes", 2, cancels)
        b.runtime.transfers.download(b.conversation(), id)
        assertTrue(until(200) { b.stored(id, a) != null })
        assertArrayEquals(bytes, b.stored(id, a))
        assertEquals(1, b.chat.fileDao().sharing(b.conversation().toString(), "$id"))
        assertTrue(until { a.chat.groupDao().delivery(b.identity, "$id")!!.sendStatus == SendStatus.Settled })
    }
}
