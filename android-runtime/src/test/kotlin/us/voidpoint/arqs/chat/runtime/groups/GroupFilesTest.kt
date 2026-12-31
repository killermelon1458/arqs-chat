package us.voidpoint.arqs.chat.runtime.groups

import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.core.limits.LimitValues
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.GroupState as Stored
import us.voidpoint.arqs.chat.runtime.storage.ChunkTransferEntity
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.runtime.storage.SendStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class GroupFilesTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private val codec = createChatCodec()

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun node(files: Boolean = true) = Node(network, CHAT_FEATURES, groups = true, groupFiles = files).also { nodes += it }

    private suspend fun settle(rounds: Int = 4, without: Node? = null) =
        repeat(rounds) {
            nodes.forEach { it.now += 1_000 }
            nodes.forEach { if (it !== without) it.runtime.sync() }
        }

    /** Runs everyone but [without] until [done] or the round limit. */
    private suspend fun until(rounds: Int = 80, without: Node? = null, done: () -> Boolean): Boolean {
        repeat(rounds) {
            if (done()) return true
            settle(1, without)
        }
        return done()
    }

    private suspend fun invited(thirdHasFiles: Boolean = true): Triple<Node, Node, Node> {
        val a = node()
        val b = node()
        val c = node(thirdHasFiles)
        connect(a, b)
        connect(a, c)
        connect(b, c)
        settle()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip")
        settle()
        return Triple(a, b, c)
    }

    /** Three members of one active group. */
    private suspend fun active(thirdHasFiles: Boolean = true): Triple<Node, Node, Node> {
        val members = invited(thirdHasFiles)
        members.second.accept()
        members.third.accept()
        settle()
        assertTrue(nodes.all { it.view().state == GroupState.Active })
        return members
    }

    private fun Node.view(): GroupView = runtime.groupChats.views(identity).single()
    private fun Node.conversation(): UUID = view().conversation.value
    private fun Node.accept() = runtime.groupChats.accept(identity, conversation().toString())
    private fun Node.rows() = chat.messageDao().history(conversation().toString())
    private fun Node.own(id: UUID) = rows().single { it.messageId == id.toString() }
    private fun Node.copy(id: UUID, member: Node): GroupDeliveryEntity =
        chat.groupDao().delivery(member.identity, id.toString())!!

    private fun Node.setPacketKib(kib: Int) = limitStore.save(LimitValues(packetBytes = kib * 1024L))

    private fun content(size: Int) = Random(size).nextBytes(size)

    private fun Node.offer(bytes: ByteArray, id: UUID = UUID.randomUUID()): Admission<*> {
        val source = File.createTempFile("group", ".bin").apply { writeBytes(bytes); deleteOnExit() }
        return runtime.transfers.sendToGroup(conversation(), id, "photo.jpg", "image/jpeg", source) { null }
    }

    private fun Node.share(bytes: ByteArray): UUID {
        val id = UUID.randomUUID()
        val result = offer(bytes, id)
        assertTrue("$result", result is Admission.Accepted<*>)
        return id
    }

    /** How the transfer of [id] with [peer] stands here. */
    private fun Node.state(id: UUID, peer: Node): String? = record(id, peer)?.state
    private fun Node.record(id: UUID, peer: Node): ChunkTransferEntity? {
        val transfer = chat.fileDao().file(identity, peer.identity, "$id")?.let { it.transferId ?: it.messageId }
            ?: chat.groupDao().delivery(peer.identity, "$id")?.transferId ?: "$id"
        return chat.transferDao().transfer(chat.installationDao().contact(contactId(peer))!!.relationshipId!!, transfer)
    }

    private fun Node.stored(id: UUID, sender: Node) = chat.fileDao().file(identity, sender.identity, id.toString())
        ?.localName?.let { runtime.files.file(it)!!.readBytes() }

    private fun Node.download(id: UUID) = runtime.transfers.download(conversation(), id)
    private fun Node.block(peer: Node) {
        runtime.lifecycle.setBlocked(contactId(peer), true)
        runtime.groupChats.contactEnded(identity, peer.identity)
    }

    /** What a badly behaved build might send, as if [sender] had. */
    private fun Node.receive(sender: Node, content: ChatContent.FileOffer) {
        val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(now), content)
        val bytes = (codec.encode(event, CodecLimits(131_072, 4)) as CodecResult.Value).value
        chat.inTransaction { runtime.groupChats.receive(identity, sender.identity, event, bytes, "${event.id}") }
        val context = chat.installationDao().contact(contactId(sender))!!.relationshipId!!
        runtime.transfers.offered(context, content.transferId, content.size, content.group)
    }

    private fun Node.groupId() = chat.groupDao().groups(identity).single().groupId

    @Test
    fun everyMemberGetsTheFileOnceItIsAskedForAndOneCopyIsStored() = runBlocking {
        val (a, b, c) = active()
        val bytes = content(700_000)
        val id = a.share(bytes)
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        assertEquals("one line in the group and none in a direct chat", 1, a.rows().size)
        assertTrue(a.history(b).isEmpty() && b.history(a).isEmpty() && c.history(a).isEmpty())
        assertNull(b.stored(id, a))
        assertEquals("nothing is confirmed yet", Evidence.Queued, a.own(id).evidence)

        assertTrue(b.download(id) is Admission.Accepted<*>)
        assertTrue(until { a.copy(id, b).evidence == Evidence.PeerAccepted })
        assertArrayEquals(bytes, b.stored(id, a))
        assertEquals("one member still has not got it", Evidence.Queued, a.own(id).evidence)
        assertEquals(SendStatus.Sending, a.own(id).sendStatus)

        assertTrue(c.download(id) is Admission.Accepted<*>)
        assertTrue(until { a.copy(id, c).evidence == Evidence.PeerAccepted })
        assertArrayEquals(bytes, c.stored(id, a))
        assertEquals(Evidence.PeerAccepted, a.own(id).evidence)
        assertEquals(SendStatus.Settled, a.own(id).sendStatus)
        assertEquals(1, File(a.storedFiles().single { it.name == "chunked" }, "src").list()!!.size)
    }

    @Test
    fun aMemberWhoIsAwayDoesNotHoldUpTheOther() = runBlocking {
        val (a, b, c) = active()
        val bytes = content(900_000)
        val id = a.share(bytes)
        assertTrue(until(without = c) { b.state(id, a) == "Offered" })
        b.download(id)
        assertTrue(until(without = c) { a.copy(id, b).evidence == Evidence.PeerAccepted })
        assertEquals(SendStatus.Sending, a.copy(id, c).sendStatus)
        assertTrue("back again", until { c.state(id, a) == "Offered" })
        c.download(id)
        assertTrue(until { a.copy(id, c).evidence == Evidence.PeerAccepted })
        assertArrayEquals(bytes, c.stored(id, a))
    }

    @Test
    fun decliningEndsOnlyTheOwnCopy() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        assertTrue(c.runtime.transfers.cancel(c.conversation(), id))
        b.download(id)
        assertTrue(until { a.copy(id, b).evidence == Evidence.PeerAccepted && a.copy(id, c).sendStatus == SendStatus.Failed })
        assertEquals("TRANSFER_ByPeer", a.copy(id, c).failureReason)
        assertEquals("a choice of theirs is no failure of the message", SendStatus.Settled, a.own(id).sendStatus)
        // Sending again goes to the one who has not got it, as a message of its own.
        assertTrue(a.runtime.transfers.sendAgain(a.conversation(), id) is Admission.Accepted<*>)
        val again = UUID.fromString(a.rows().last().messageId)
        assertEquals(listOf(c.identity), a.chat.groupDao().deliveries(a.identity, "$again").map { it.member })
        assertTrue(until { c.state(again, a) == "Offered" })
        assertNull(b.state(again, a))
    }

    @Test
    fun leavingStopsTheTransferAndKeepsWhatIsFinished() = runBlocking {
        val (a, b, c) = active()
        nodes.forEach { it.setPacketKib(64) }
        val done = a.share(content(100_000))
        val half = a.share(content(6_000_000))
        assertTrue(until { listOf(b, c).all { it.state(done, a) == "Offered" && it.state(half, a) == "Offered" } })
        listOf(b, c).forEach { it.download(done) }
        assertTrue(until { listOf(b, c).all { it.stored(done, a) != null } })
        c.download(half)
        assertTrue(until { (c.record(half, a)?.validatedCount ?: 0) > 0 })
        assertEquals("Active", c.state(half, a))
        c.runtime.groupChats.leave(c.identity, c.conversation().toString())
        settle(6)
        assertEquals("Cancelled", c.state(half, a))
        assertEquals("Cancelled", a.state(half, c))
        assertTrue(a.copy(half, c).gone)
        assertTrue("what arrived stays", c.stored(done, a) != null)
        assertNull(c.stored(half, a))
        val sent = a.record(half, c)!!.chunkSends
        b.download(half)
        assertTrue("the other goes on", until(200) { b.stored(half, a) != null })
        assertEquals(sent, a.record(half, c)!!.chunkSends)
        assertEquals("only the one who stayed counts", SendStatus.Settled, a.own(half).sendStatus)
    }

    @Test
    fun blockingStopsTheTransferToThatMember() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        a.block(b)
        settle(6)
        // Blocking leaves the group, so nothing goes to the other member either.
        b.download(id)
        c.download(id)
        settle(10)
        assertNull(b.stored(id, a))
        assertNull(c.stored(id, a))
        assertTrue(listOf(b, c).all { a.state(id, it) == "Cancelled" })
    }

    @Test
    fun aLargeFileGoesToOneMemberAtATimeAndAPausedOneGivesUpItsTurn() = runBlocking {
        val (a, b, c) = active()
        nodes.forEach { it.setPacketKib(64) }
        val bytes = content(6_000_000)
        val id = a.share(bytes)
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        b.download(id)
        assertTrue(until { a.state(id, b) == "Active" })
        c.download(id)
        settle(3)
        assertEquals("Active", a.state(id, b))
        assertEquals("waits for its turn", "Offered", a.state(id, c))
        assertTrue(a.copy(id, c).acceptedFrame != null)
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, true, b.identity))
        assertTrue(until { a.state(id, c) == "Active" })
        assertTrue(until(200) { c.stored(id, a) != null })
        assertNull(b.stored(id, a))
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, false, b.identity))
        assertTrue(until(200) { b.stored(id, a) != null })
        assertArrayEquals(bytes, b.stored(id, a))
        assertArrayEquals(bytes, c.stored(id, a))
    }

    /** B has the file. Then the server takes smaller packets only, while C's copy is under way. */
    private suspend fun refusedForItsSize(before: (Node) -> Unit): Triple<Node, Node, UUID> {
        val (a, b, c) = active()
        nodes.forEach { it.setPacketKib(1024) }
        network.maxPacketBytes = 1_048_576
        val id = a.share(content(8_000_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        b.download(id)
        assertTrue(until(200) { a.state(id, b) == "Done" })
        c.download(id)
        assertTrue(until { a.state(id, c) == "Active" })
        before(a)
        network.maxPacketBytes = 262_144
        assertTrue(until { a.state(id, c) == "Cancelled" })
        return Triple(a, c, id)
    }

    @Test
    fun aCopyRefusedForItsSizeIsOfferedAgain() = runBlocking {
        val (a, c, id) = refusedForItsSize { }
        assertEquals("TRANSFER_PacketSize", a.copy(id, c).failureReason)
        assertEquals("the new one is C's", 2, a.rows().size)
        assertEquals("what is left of the old one is B's", Evidence.PeerAccepted, a.own(id).evidence)
    }

    @Test
    fun aCopyThatCannotBeOfferedAgainIsNotShownAsDelivered() = runBlocking {
        val (a, c, id) = refusedForItsSize { a ->
            File(a.storedFiles().single { it.name == "chunked" }, "src").listFiles()!!.forEach { it.delete() }
        }
        assertEquals("TRANSFER_TooLarge", a.copy(id, c).failureReason)
        assertEquals(1, a.rows().size)
        assertTrue(a.own(id).evidence!! < Evidence.PeerAccepted)
        assertEquals(SendStatus.Failed, a.own(id).sendStatus)
    }

    @Test
    fun aSmallFileGoesToEveryoneAtOnce() = runBlocking {
        val (a, b, c) = active()
        nodes.forEach { it.setPacketKib(64) }
        val id = a.share(content(4_000_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        b.download(id)
        c.download(id)
        assertTrue(until(10) { a.state(id, b) == "Active" && a.state(id, c) == "Active" })
    }

    @Test
    fun aPauseBeforeTheFirstPieceHoldsEveryCopyUntilItIsLifted() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, true))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        b.download(id)
        c.download(id)
        settle(10)
        assertEquals("Offered", a.state(id, b))
        assertTrue(a.runtime.transfers.pause(a.conversation(), id, false))
        assertTrue(until { listOf(b, c).all { it.stored(id, a) != null } })
    }

    @Test
    fun cancellingEndsItForOneMemberOrForAll() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        assertTrue(a.runtime.transfers.cancel(a.conversation(), id, b.identity))
        assertTrue(until { b.state(id, a) == "Cancelled" })
        assertEquals("Offered", c.state(id, a))
        assertTrue(a.runtime.transfers.cancel(a.conversation(), id))
        assertTrue(until { c.state(id, a) == "Cancelled" })
        assertFalse(a.runtime.transfers.cancel(a.conversation(), id))
    }

    @Test
    fun itSurvivesARestartOnEverySide() = runBlocking {
        val (a, b, c) = active()
        nodes.forEach { it.setPacketKib(64) }
        val bytes = content(6_000_000)
        val id = a.share(bytes)
        a.restart()
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        b.restart()
        b.download(id)
        c.download(id)
        assertTrue(until { a.record(id, b)!!.chunkSends + a.record(id, c)!!.chunkSends > 5 })
        nodes.forEach { it.restart() }
        assertTrue(until(300) { listOf(b, c).all { it.stored(id, a) != null } })
        assertArrayEquals(bytes, b.stored(id, a))
        assertArrayEquals(bytes, c.stored(id, a))
        assertTrue(until { a.own(id).evidence == Evidence.PeerAccepted })
    }

    @Test
    fun aSendCutOffBeforeItsOffersIsCompletedAfterARestart() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        a.chat.transferDao().all().forEach { a.chat.transferDao().delete(it.context, it.transferId) }
        a.restart()
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
    }

    @Test
    fun aFileThatComesBeforeTheGroupIsActiveIsShownOnceItIs() = runBlocking {
        val (a, b, c) = invited()
        c.accept()
        c.runtime.sync()
        b.accept()
        // C's app learns last that everyone accepted.
        settle(4, without = c)
        assertTrue(until(without = c) { a.view().state == GroupState.Active })
        val id = a.share(content(600_000))
        settle(3, without = c)
        assertTrue(until { c.state(id, a) == "Offered" })
        assertEquals(1, c.rows().size)
        c.download(id)
        assertTrue(until { c.stored(id, a) != null })
    }

    @Test
    fun aFileSeenBeforeItArrivedIsReadOnlyOnceItHas() = runBlocking {
        val (a, b, _) = active()
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" })
        val messages = b.runtime.groupChats.messages
        messages.markShown(b.identity, b.conversation().toString(), setOf(id))
        settle()
        assertEquals(Evidence.Queued, a.copy(id, b).evidence)
        b.download(id)
        assertTrue(until { a.copy(id, b).evidence == Evidence.PeerAccepted })
        messages.markShown(b.identity, b.conversation().toString(), setOf(id))
        assertTrue(until { a.copy(id, b).evidence == Evidence.Read })
    }

    @Test
    fun anOfferIsTakenOnlyForAnActiveGroupOfItsSender() = runBlocking {
        val (a, b, c) = active()
        val outsider = node()
        connect(outsider, b)
        settle()
        val group = b.groupId()
        val message = UUID.randomUUID()
        fun offer(name: String, id: UUID = message, to: String = group) = ChatContent.FileOffer(
            UUID.randomUUID(), name, "application/octet-stream", 10_000_000, ChatContent.GroupFile(to, id),
        )
        b.receive(outsider, offer("x.bin"))
        b.receive(a, offer("x.bin", to = "ab".repeat(32)))
        assertTrue(b.rows().isEmpty())
        assertTrue(b.chat.transferDao().all().isEmpty())
        // An ID that this chat has already belongs to whoever used it first.
        b.receive(a, offer("x.bin"))
        b.receive(c, offer("y.bin"))
        assertEquals(listOf("x.bin"), b.rows().map { it.content })
        assertEquals(a.identity, b.rows().single().senderIdentityId)
        a.runtime.groupChats.leave(a.identity, a.conversation().toString())
        settle()
        b.receive(a, offer("late.bin", UUID.randomUUID()))
        assertFalse(b.rows().any { it.content == "late.bin" })
    }

    @Test
    fun aHeldOfferUnderATakenIdIsAnsweredToo() = runBlocking {
        val (a, b, c) = active()
        val dao = b.chat.groupDao()
        val group = dao.group(b.groupId())!!
        val shared = ChatContent.GroupFile(group.groupId, UUID.randomUUID())
        dao.update(group.copy(state = Stored.Accepted))
        b.receive(a, ChatContent.FileOffer(UUID.randomUUID(), "x.bin", "application/octet-stream", 10_000_000, shared))
        b.now += 1
        b.receive(c, ChatContent.FileOffer(UUID.randomUUID(), "y.bin", "application/octet-stream", 10_000_000, shared))
        assertTrue(b.rows().isEmpty())
        dao.update(dao.group(group.groupId)!!.copy(state = Stored.Active))
        b.chat.inTransaction { b.runtime.groupChats.messages.release(group.groupId) }
        assertEquals("one of the two is shown", 1, b.rows().size)
        fun refusals(peer: Node) = b.chat.outboxDao().outboxFor(peer.identity, "Control").count { "cancel:" in it.dedupeKey }
        assertTrue(until { refusals(a) + refusals(c) > 0 })
        val shown = b.rows().single().senderIdentityId
        assertEquals(if (shown == a.identity) 0 to 1 else 1 to 0, refusals(a) to refusals(c))
        // The other one is an ordinary offer now, although it is the first file this app ever had.
        assertTrue(until { b.chat.transferDao().all().size == 1 })
    }

    @Test
    fun theDirectAndTheGroupChatDoNotMix() = runBlocking {
        val (a, b, c) = active()
        val group = a.share(content(600_000))
        val source = File.createTempFile("direct", ".bin").apply { writeBytes(content(500_000)); deleteOnExit() }
        val direct = UUID.randomUUID()
        assertTrue(a.runtime.transfers.send(a.conversationId(b), direct, "d.bin", "text/plain", source) { null } is Admission.Accepted<*>)
        assertTrue(until { b.state(group, a) == "Offered" && b.state(direct, a) == "Offered" })
        assertEquals(listOf("$group"), b.rows().map { it.messageId })
        assertEquals(listOf("$direct"), b.history(a).map { it.messageId })
        assertNull(c.state(direct, a))
        // Neither chat can act on the other's file.
        assertFalse(b.runtime.transfers.cancel(b.conversation(), direct))
        assertFalse(b.runtime.transfers.cancel(b.conversationId(a), group))
        assertTrue(b.runtime.transfers.download(b.conversationId(a), group) is Admission.Rejected)
    }

    @Test
    fun anAppWithoutGroupFilesIsLeftOut() = runBlocking {
        val (a, b, c) = active(thirdHasFiles = false)
        assertTrue(a.view().canSendFiles)
        assertFalse(c.view().canSendFiles)
        assertEquals(ErrorCode.Unsupported, (c.offer(content(10_000)) as Admission.Rejected).error.code)
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" })
        settle()
        assertEquals(SendStatus.Failed, a.copy(id, c).sendStatus)
        assertEquals("Unsupported", a.copy(id, c).failureReason)
        assertTrue(c.rows().isEmpty())
        assertNull(a.state(id, c))
    }

    @Test
    fun deletingTheMessageEndsItsTransfersAndRemovesTheFile() = runBlocking {
        val (a, b, c) = active()
        val id = a.share(content(600_000))
        assertTrue(until { b.state(id, a) == "Offered" && c.state(id, a) == "Offered" })
        a.runtime.groupChats.messages.delete(a.identity, a.conversation().toString(), id, a.own(id).localOrder)
        assertTrue(until { b.state(id, a) == "Cancelled" && c.state(id, a) == "Cancelled" })
        a.runtime.transfers.sweep()
        assertTrue(File(a.storedFiles().single { it.name == "chunked" }, "src").list()!!.isEmpty())
    }

    @Test
    fun automaticDownloadsFollowTheLimitForGroups() = runBlocking {
        val (a, b, c) = active()
        b.downloads.groups = us.voidpoint.arqs.chat.contract.DownloadLimits(5L shl 20, 5L shl 20)
        val small = a.share(content(5 shl 20))
        val large = a.share(content((5 shl 20) + 1))
        assertTrue(until(300) { b.stored(small, a) != null && b.state(large, a) == "Offered" })
        settle(5)
        assertEquals("Offered", b.state(large, a))
        assertEquals("the other member's limit is their own", "Offered", c.state(small, a))
    }
}
