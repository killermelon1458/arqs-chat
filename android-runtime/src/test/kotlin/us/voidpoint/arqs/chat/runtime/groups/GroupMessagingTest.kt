package us.voidpoint.arqs.chat.runtime.groups

import us.voidpoint.arqs.chat.runtime.storage.MessageInsertion
import us.voidpoint.arqs.chat.runtime.storage.IncomingMessage
import us.voidpoint.arqs.chat.core.ports.GroupDescriptor
import java.time.Instant
import java.util.UUID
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
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.GroupState as StoredState
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.Trust

private const val DAY_MS = 24L * 3600 * 1000

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class GroupMessagingTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private val codec = createChatCodec()

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun node() = Node(network, groups = true).also { nodes += it }

    private suspend fun settle(rounds: Int = 4) = repeat(rounds) { nodes.forEach { it.runtime.sync() } }

    private suspend fun paired(): Triple<Node, Node, Node> {
        val a = node()
        val b = node()
        val c = node()
        connect(a, b)
        connect(a, c)
        connect(b, c)
        settle()
        return Triple(a, b, c)
    }

    /** Three members of one active group. */
    private suspend fun active(): Triple<Node, Node, Node> {
        val (a, b, c) = paired()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip")
        settle()
        b.accept()
        c.accept()
        settle()
        assertTrue(nodes.all { it.view().state == GroupState.Active })
        return Triple(a, b, c)
    }

    private fun Node.view(): GroupView = runtime.groupChats.views(identity).single()
    private fun Node.conversation() = view().conversation.value.toString()
    private fun Node.accept() = runtime.groupChats.accept(identity, conversation())
    private fun Node.history(): List<MessageEntity> = chat.messageDao().history(conversation())
    private fun Node.texts() = history().filter { it.contentType == "text.v1" }.map { it.content }
    private fun Node.lines() = history().filter { it.contentType == MEMBER_LEFT_CONTENT }.map { it.senderIdentityId }
    private fun Node.row(text: String) = history().single { it.content == text }
    private fun Node.deliveries(id: UUID) =
        chat.groupDao().deliveries(identity, id.toString()).associateBy { it.member }

    private fun Node.trySend(text: String, reply: Pair<String, UUID>? = null, id: UUID = UUID.randomUUID()) =
        runtime.groupChats.messages.send(
            identity,
            SendText(id, ConversationId(UUID.fromString(conversation())), text, reply?.second?.let(::MessageId), reply?.first),
        )

    private fun Node.say(text: String, reply: Pair<String, UUID>? = null, id: UUID = UUID.randomUUID()): UUID {
        val result = trySend(text, reply, id)
        assertTrue("$result", result is Admission.Accepted<*>)
        return id
    }

    private fun Node.read() {
        val shown = history().mapTo(HashSet()) { UUID.fromString(it.messageId) }
        runtime.groupChats.messages.markShown(identity, conversation(), shown)
    }

    /** In the engine's order. */
    private fun Node.block(peer: Node) {
        runtime.lifecycle.setBlocked(contactId(peer), true)
        runtime.groupChats.contactEnded(identity, peer.identity)
    }

    private fun take(from: Node, to: Node) = synchronized(network) {
        val inbox = network.inboxes[to.endpoint] ?: return@synchronized emptyList()
        inbox.filter { it.packet.from == from.endpoint }.also { inbox.removeAll(it.toSet()) }
    }

    private fun sent(from: Node, to: Node) = from.submitted.count { it.to == to.endpoint }

    private fun assertRefused(code: ErrorCode, result: Admission<*>) =
        assertEquals(code, (result as Admission.Rejected).error.code)

    /** An event a well-behaved build would not send, as if [sender] had. */
    private fun Node.receive(sender: Node, content: ChatContent, id: UUID = UUID.randomUUID()) {
        val event = ChatEvent(id, Instant.ofEpochMilli(now), content)
        val bytes = (codec.encode(event, CodecLimits(131_072, 4)) as CodecResult.Value).value
        chat.inTransaction {
            runtime.groupChats.receive(identity, sender.identity, event, bytes, bytes.contentHashCode().toString() + id)
        }
    }

    private fun Node.groupId() = chat.groupDao().groups(identity).single().groupId

    // Sending and receiving

    @Test
    fun oneMessageHasOneRowAndASeparateDeliveryToEachMember() = runBlocking {
        val (a, b, c) = active()
        val id = a.say("hello")
        a.say("hello", id = id)
        assertRefused(ErrorCode.Invalid, a.trySend("something else", id = id))
        assertRefused(ErrorCode.Invalid, a.trySend("   "))
        assertRefused(ErrorCode.Oversize, a.trySend("x".repeat(200_000)))
        assertEquals(1, a.history().size)
        assertEquals(setOf(b.identity, c.identity), a.deliveries(id).keys)
        settle()
        val packets = listOf(b, c).map { a.attempts(it).single() }
        assertEquals(2, packets.map { it.packetId }.toSet().size)
        assertFalse(packets[0].envelope.contentEquals(packets[1].envelope))
        for (peer in listOf(b, c)) {
            assertEquals(listOf("hello"), peer.texts())
            assertEquals(a.identity, peer.row("hello").senderIdentityId)
            assertEquals(1, peer.view().unread)
        }
        assertEquals(Evidence.PeerAccepted, a.row("hello").evidence)
        assertEquals(SendStatus.Settled, a.row("hello").sendStatus)
        assertTrue("nobody has read it", a.deliveries(id).values.all { it.readAtMs == null })
        assertNull("the bytes are not kept", a.chat.groupDao().message(a.identity, id.toString())!!.payload)
        assertTrue(nodes.all { n -> n.history().size == 1 })
        assertTrue(a.history(b).isEmpty() && b.history(a).isEmpty())

        b.read()
        settle()
        assertEquals(0, b.view().unread)
        assertEquals(Evidence.Read, a.deliveries(id).getValue(b.identity).evidence)
        assertEquals("not read by all", Evidence.PeerAccepted, a.row("hello").evidence)
        val first = a.deliveries(id).getValue(b.identity).readAtMs!!
        assertNull(a.deliveries(id).getValue(c.identity).readAtMs)
        Thread.sleep(5)
        c.read()
        settle()
        assertEquals("the first time counts", first, a.deliveries(id).getValue(b.identity).readAtMs)
        assertTrue(a.deliveries(id).getValue(c.identity).readAtMs!! > first)
        a.chat.inTransaction { a.chat.saveDelivery(a.deliveries(id).getValue(b.identity).copy(updatedAtMs = first + 9_000)) }
        assertEquals("nor does a later change move it", first, a.deliveries(id).getValue(b.identity).readAtMs)
        assertEquals(Evidence.Read, a.row("hello").evidence)
    }

    @Test
    fun anOfflineMemberGetsItLaterAndARetryTouchesOnlyThem() = runBlocking {
        val (a, b, c) = active()
        val id = a.say("hello")
        a.runtime.sync()
        assertTrue(take(a, c).isNotEmpty())
        b.runtime.sync()
        a.runtime.sync()
        assertEquals(Evidence.PeerAccepted, a.deliveries(id).getValue(b.identity).evidence)
        assertEquals(Evidence.ServerAccepted, a.deliveries(id).getValue(c.identity).evidence)
        assertEquals(Evidence.ServerAccepted, a.row("hello").evidence)

        a.now += 8 * DAY_MS
        assertTrue(a.runtime.groupChats.messages.unconfirmed(a.identity, id))
        val toB = sent(a, b)
        val toC = sent(a, c)
        val retried = a.runtime.groupChats.messages.retry(a.identity, a.conversation(), id)
        assertTrue("$retried", retried is Admission.Accepted)
        a.runtime.sync()
        assertEquals(toB, sent(a, b))
        assertEquals(toC + 1, sent(a, c))
        settle()
        assertEquals(listOf("hello"), c.texts())
        assertEquals(Evidence.PeerAccepted, a.row("hello").evidence)
    }

    @Test
    fun aCopyWithoutARouteStaysFailedUntilTheUserSendsItAgain() = runBlocking {
        val (a, b, c) = active()
        val route = a.chat.transportDao().activeRoute(a.contactId(c))!!
        a.runtime.lifecycle.disconnect(a.contactId(c))
        network.links.links.removeAll { it.id.toString() == route.linkId }
        val id = a.say("hello")
        settle()
        val failed = a.deliveries(id).getValue(c.identity)
        assertEquals(SendStatus.Failed, failed.sendStatus)
        assertTrue(failed.retryable)
        assertEquals(SendStatus.Failed, a.row("hello").sendStatus)
        assertEquals(Evidence.PeerAccepted, a.deliveries(id).getValue(b.identity).evidence)
        assertTrue(c.texts().isEmpty())

        a.chat.supportDatabase().execSQL("DELETE FROM route WHERE contactId = ?", arrayOf<Any>(a.contactId(c)))
        a.chat.supportDatabase().execSQL("DELETE FROM cleanup_task")
        val again = UUID.randomUUID()
        a.route(c, again, a.contactId(c))
        c.chat.supportDatabase().execSQL(
            "UPDATE route SET linkId = ? WHERE contactId = ?", arrayOf<Any>(again.toString(), c.contactId(a)),
        )
        settle()
        assertTrue("nothing is sent again by itself", c.texts().isEmpty())
        assertTrue(a.runtime.groupChats.messages.retry(a.identity, a.conversation(), id) is Admission.Accepted)
        settle()
        assertEquals(listOf("hello"), c.texts())
        assertEquals(Evidence.PeerAccepted, a.row("hello").evidence)
        assertNull(a.chat.groupDao().message(a.identity, id.toString())!!.payload)
    }

    @Test
    fun aMissingLinkHoldsOneCopyUntilItReturns() = runBlocking {
        val (a, _, c) = active()
        val route = a.chat.transportDao().activeRoute(a.contactId(c))!!
        a.chat.transportDao().updateRoute(route.copy(status = RouteState.Unavailable))
        network.links.links.removeAll { it.id.toString() == route.linkId }
        a.say("hello")
        settle()
        assertTrue(c.texts().isEmpty())
        a.chat.transportDao().updateRoute(route)
        network.links.links += RouteLink(UUID.fromString(route.linkId), a.endpoint, c.endpoint, true)
        a.now += 10 * 60_000
        settle()
        assertEquals(listOf("hello"), c.texts())
    }

    @Test
    fun sendingSurvivesProcessDeathAndASecondEnvelopeShowsNothingTwice() = runBlocking {
        val (a, b, c) = active()
        val id = a.say("hello")
        a.restart()
        a.runtime.sync()
        b.loseAcks = true
        b.runtime.sync()
        b.restart()
        b.loseAcks = false
        settle()
        assertEquals(listOf("hello"), b.texts())
        assertEquals(listOf("hello"), c.texts())
        assertEquals(1, b.view().unread)
        assertEquals(Evidence.PeerAccepted, a.row("hello").evidence)
        assertEquals(1, a.deliveries(id).values.count { it.member == b.identity })
    }

    @Test
    fun repliesNameTheirAuthorAndEqualIdsOfTwoSendersStayApart() = runBlocking {
        val (a, b, c) = active()
        val id = a.say("from a")
        settle()
        b.say("from b", id = id)
        settle()
        assertEquals(2, c.history().size)
        assertRefused(ErrorCode.Invalid, c.runtime.groupChats.messages.send(
            c.identity, SendText(UUID.randomUUID(), c.view().conversation, "who?", MessageId(id)),
        ))
        c.say("answer", reply = b.identity to id)
        settle()
        val answer = a.row("answer")
        assertEquals(b.identity, a.chat.groupDao().message(c.identity, answer.messageId)!!.replySender)
        assertEquals(id.toString(), answer.replyToId)
    }

    @Test
    fun onlyAMembersOwnTextAndReceiptsCount() = runBlocking {
        val (a, b, _) = active()
        val outsider = node()
        val id = a.say("hello")
        a.runtime.sync()
        val group = a.groupId()
        val read = ChatContent.GroupReceipt(group, id, ChatContent.Receipt.Kind.Read)
        a.receive(outsider, read)
        a.receive(b, read.copy(groupId = "0".repeat(64)))
        a.receive(b, read.copy(forMessageId = UUID.randomUUID()))
        assertTrue(a.deliveries(id).values.all { it.evidence < Evidence.PeerAccepted })
        a.receive(b, read)
        a.receive(b, read.copy(kind = ChatContent.Receipt.Kind.Delivered))
        assertEquals(Evidence.Read, a.deliveries(id).getValue(b.identity).evidence)

        a.receive(outsider, ChatContent.GroupText(group, "let me in", null))
        val same = UUID.randomUUID()
        a.receive(b, ChatContent.GroupText(group, "first", null), same)
        a.receive(b, ChatContent.GroupText(group, "changed", null), same)
        a.receive(b, ChatContent.GroupText("1".repeat(64), "moved", null), same)
        assertEquals(listOf("hello", "first"), a.texts())
    }

    // Texts that arrive before their group is active here

    @Test
    fun aTextFromSomeoneAlreadyInIsHeldUntilThisMemberIsActive() = runBlocking {
        val (a, b, c) = paired()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip")
        settle()
        b.accept()
        b.runtime.sync()
        val vote = take(b, c)
        assertTrue(vote.isNotEmpty())
        c.accept()
        settle()
        assertEquals(GroupState.Active, a.view().state)
        assertEquals(GroupState.Waiting, c.view().state)

        val id = a.say("early")
        settle()
        assertTrue("not shown", c.history().isEmpty())
        assertEquals(0, c.view().unread)
        assertEquals("no receipt", Evidence.ServerAccepted, a.deliveries(id).getValue(c.identity).evidence)
        c.restart()

        synchronized(network) { network.inboxes.getValue(c.endpoint).addAll(vote) }
        settle()
        assertEquals(GroupState.Active, c.view().state)
        assertEquals(listOf("early"), c.texts())
        assertEquals(1, c.view().unread)
        assertEquals(Evidence.PeerAccepted, a.deliveries(id).getValue(c.identity).evidence)
    }

    @Test
    fun aHeldTextWaitsWhileItsSendersTrustIsInQuestion() = runBlocking {
        val (a, b, _) = active()
        val dao = a.chat.installationDao()
        val contact = dao.contact(a.contactId(b))!!
        a.receive(b, ChatContent.GroupText("4".repeat(64), "other group", null))
        dao.updateContact(contact.copy(trust = Trust.ReplacementRequired))
        val group = a.groupId()
        val stored = a.chat.groupDao().group(group)!!
        a.chat.groupDao().update(stored.copy(state = StoredState.Accepted))
        a.receive(b, ChatContent.GroupText(group, "later", null))
        a.chat.groupDao().update(stored)
        a.runtime.groupChats.advance(a.identity)
        assertTrue(a.texts().isEmpty())
        dao.updateContact(contact)
        a.runtime.groupChats.advance(a.identity)
        assertEquals(listOf("later"), a.texts())
    }

    @Test
    fun aTextBeforeTheProposalNeedsTheUsersYesAndIsDroppedWithADecline() = runBlocking {
        val (a, b, c) = active()
        val group = a.groupId()
        val d = node()
        val unknown = "2".repeat(64)
        d.receive(a, ChatContent.GroupText(unknown, "who knows", null))
        assertTrue(d.chat.groupDao().groups(d.identity).isEmpty())
        assertEquals(1, d.chat.groupDao().heldTexts(d.identity).size)
        d.now += 7 * DAY_MS + 1
        d.runtime.groupChats.advance(d.identity)
        assertTrue(d.chat.groupDao().heldTexts(d.identity).isEmpty())
        assertEquals(1, d.chat.installation()!!.groupRefusals)

        for (i in 1..40) b.receive(c, ChatContent.GroupText(unknown, "spam $i", null))
        assertEquals(32, b.chat.groupDao().heldTexts(b.identity).size)
        assertEquals(8, b.chat.installation()!!.groupRefusals)
        assertFalse(group == unknown)
    }

    // Leaving, blocking, removal and replacement

    @Test
    fun whoeverLeavesGetsNothingMoreAndTheOthersCarryOn() = runBlocking {
        val (a, b, c) = active()
        val missed = a.say("before")
        a.runtime.sync()
        assertTrue(take(a, c).isNotEmpty())
        c.runtime.groupChats.leave(c.identity, c.conversation())
        c.runtime.groupChats.leave(c.identity, c.conversation())
        assertEquals(GroupState.Left, c.view().state)
        assertRefused(ErrorCode.Cancelled, c.trySend("gone"))
        settle()
        assertEquals(listOf(c.identity), a.lines())
        assertEquals(listOf(c.identity), b.lines())
        assertEquals(GroupState.Active, a.view().state)
        val delivery = a.deliveries(missed).getValue(c.identity)
        assertTrue(delivery.gone)
        assertFalse(delivery.retryable)
        assertEquals("the recipients of a message never shrink", 2, a.deliveries(missed).size)
        assertRefused(ErrorCode.Invalid, a.runtime.groupChats.messages.retry(a.identity, a.conversation(), missed))

        val toC = sent(a, c)
        val later = a.say("after")
        assertEquals(setOf(b.identity), a.deliveries(later).keys)
        settle()
        a.now += 8 * DAY_MS
        settle()
        assertEquals(toC, sent(a, c))
        assertEquals(listOf("before", "after"), b.texts())
        assertTrue(c.texts().isEmpty())
        // Direct messages and the pairing are untouched.
        a.send(c, "still friends")
        settle()
        assertEquals("still friends", c.history(a).single().content)

        b.runtime.groupChats.leave(b.identity, b.conversation())
        settle()
        assertFalse(a.view().canSend)
        assertRefused(ErrorCode.Cancelled, a.trySend("anyone?"))
        assertEquals(listOf("before", "after"), a.texts())
    }

    @Test
    fun oneOfFourLeavesAndTheOtherThreeKeepSendingToEachOther() = runBlocking {
        val (a, b, c) = paired()
        val d = node()
        listOf(a, b, c).forEach { connect(it, d) }
        settle()
        val members = listOf(a.contactId(b), a.contactId(c), a.contactId(d))
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), members, "Four")
        settle()
        listOf(b, c, d).forEach { it.accept() }
        settle(6)
        assertTrue(nodes.all { it.view().state == GroupState.Active })
        d.runtime.groupChats.leave(d.identity, d.conversation())
        settle()
        val toD = listOf(a, b, c).map { sent(it, d) }
        for ((writer, text) in listOf(a to "one", b to "two", c to "three")) {
            writer.say(text)
            settle()
        }
        listOf(a, b, c).forEach {
            assertEquals(setOf("one", "two", "three"), it.texts().toSet())
            assertEquals(listOf(d.identity), it.lines())
            assertEquals(Evidence.PeerAccepted, it.history().last { row -> row.direction == Direction.Outgoing }.evidence)
        }
        assertEquals("nothing more goes to who left", toD, listOf(a, b, c).map { sent(it, d) })
        assertTrue(d.texts().isEmpty())
    }

    @Test
    fun aTextOnItsWayWhenItsSenderLeftIsShownWithoutAReceipt() = runBlocking {
        val (a, b, c) = active()
        c.say("bye")
        c.runtime.sync()
        val text = take(c, b)
        c.runtime.groupChats.leave(c.identity, c.conversation())
        settle()
        assertEquals(listOf(c.identity), b.lines())
        val toC = sent(b, c)
        synchronized(network) { network.inboxes.getValue(b.endpoint).addAll(text) }
        settle()
        b.read()
        settle()
        assertEquals(listOf("bye"), b.texts())
        assertEquals("only the acknowledgement of the leave, which already went", toC, sent(b, c))
    }

    @Test
    fun blockingAMemberLeavesTheGroupAndNothingReachesThem() = runBlocking {
        val (a, b, c) = active()
        a.say("unsent")
        val toC = sent(a, c)
        a.block(c)
        assertEquals(GroupState.Left, a.view().state)
        settle()
        assertEquals("nothing at all, not the queued text either", toC, sent(a, c))
        assertEquals(listOf(a.identity), b.lines())
        assertEquals(GroupState.Active, b.view().state)
        b.say("still here")
        settle()
        assertEquals(listOf("unsent", "still here").takeLast(1), c.texts().filter { it == "still here" })
        a.runtime.lifecycle.setBlocked(a.contactId(c), false)
        settle()
        assertEquals("unblocking does not rejoin", GroupState.Left, a.view().state)
    }

    @Test
    fun blockingDuringSetupEndsWhatThisUserHadAgreedTo() = runBlocking {
        val (a, b, c) = paired()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), null)
        settle()
        val toC = sent(a, c)
        b.block(c)
        assertEquals("an invitation just waits", GroupState.Invited, b.view().state)
        a.block(c)
        assertEquals(GroupState.Cancelled, a.view().state)
        settle()
        assertEquals(toC, sent(a, c))
        assertEquals(GroupState.Cancelled, b.view().state)
    }

    @Test
    fun aBlockWhoseGroupsWereNotEndedIsFinishedByMaintenance() = runBlocking {
        val (a, b, c) = paired()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), null)
        settle()
        a.runtime.lifecycle.setBlocked(a.contactId(c), true)
        a.restart()
        a.runtime.groupChats.advance(a.identity)
        assertEquals(GroupState.Cancelled, a.view().state)
    }

    @Test
    fun aRemovalFoundLaterAlsoLeavesAndAReplacedIdentityOnlyDropsOut() = runBlocking {
        val (a, b, c) = active()
        // The contact now carries another identity, as after its owner reset the phone.
        val contact = b.chat.installationDao().contact(b.contactId(c))!!
        b.chat.installationDao().updateContact(
            contact.copy(identityId = "3".repeat(64), activeIdentityId = "3".repeat(64)),
        )
        b.runtime.groupChats.advance(b.identity)
        b.runtime.groupChats.advance(b.identity)
        assertEquals(GroupState.Active, b.view().state)
        assertEquals(listOf(c.identity), b.lines())
        val id = b.say("to the rest")
        assertEquals(setOf(a.identity), b.deliveries(id).keys)

        a.runtime.lifecycle.remove(a.contactId(c), deleteHistory = false)
        a.runtime.groupChats.advance(a.identity)
        assertEquals(GroupState.Left, a.view().state)
    }

    @Test
    fun trustInQuestionSuspendsWritingAndChangesNothing() = runBlocking {
        val (a, _, c) = active()
        val dao = a.chat.installationDao()
        val contact = dao.contact(a.contactId(c))!!
        dao.updateContact(contact.copy(trust = Trust.ReplacementRequired))
        a.runtime.groupChats.advance(a.identity)
        assertRefused(ErrorCode.VerificationRequired, a.trySend("wait"))
        assertFalse(a.view().canSend)
        assertEquals(GroupState.Active, a.view().state)
        dao.updateContact(contact)
        a.say("now")
        settle()
        assertEquals(listOf("now"), c.texts())
    }

    @Test
    fun deletingHereIsFinalHereAndChangesNothingElsewhere() = runBlocking {
        val (a, b, c) = active()
        val mine = a.say("mine")
        a.runtime.sync()
        val toC = take(a, c)
        val row = a.row("mine")
        a.runtime.groupChats.messages.delete(a.identity, a.conversation(), mine, row.localOrder)
        assertTrue(a.history().isEmpty())
        assertRefused(ErrorCode.Invalid, a.trySend("mine", id = mine))
        synchronized(network) { network.inboxes.getValue(c.endpoint).addAll(toC) }
        settle()
        assertEquals(listOf("mine"), c.texts())
        assertTrue(a.history().isEmpty())

        c.runtime.groupChats.messages.delete(c.identity, c.conversation(), null, null)
        c.receive(a, ChatContent.GroupText(c.groupId(), "mine", null), mine)
        assertTrue(c.history().none { it.direction == Direction.Incoming })
        assertEquals(0, c.view().unread)
        assertEquals(listOf("mine"), b.texts())
        assertEquals(GroupState.Active, c.view().state)
    }

    @Test
    fun anInvitationAndAGroupMessageAreAnnouncedOnceAndNotWhenMuted() = runBlocking {
        val (a, b, c) = paired()
        a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip")
        settle()
        b.runtime.notifications.publish()
        b.runtime.notifications.publish()
        val invitation = b.sink.posted.filter { it.conversationId == b.conversation() }
        assertEquals(listOf("Group invitation"), invitation.map { it.text }.distinct())
        assertEquals("once", 1, invitation.size)
        b.accept()
        c.accept()
        settle()

        b.sink.posted.clear()
        a.say("hello")
        settle()
        b.runtime.notifications.publish()
        val posted = b.sink.posted.single { it.conversationId == b.conversation() }
        assertEquals("Trip", posted.title)
        assertTrue(posted.text!!, posted.text!!.endsWith(": hello"))

        c.runtime.groupChats.messages.setMuted(c.identity, c.conversation(), true)
        c.sink.posted.clear()
        c.runtime.groupChats.leave(c.identity, c.conversation())
        b.sink.posted.clear()
        settle()
        b.runtime.notifications.publish()
        assertTrue("a member leaving is not announced", b.sink.posted.none { it.text?.contains("left") == true })
    }

    @Test
    fun onlyAFinishedGroupCanBeDeletedAndItDoesNotComeBack() = runBlocking {
        val (a, b, c) = active()
        a.say("kept until deleted")
        settle()
        assertRefused(ErrorCode.Invalid, b.runtime.groupChats.messages.deleteGroup(b.identity, b.conversation()))
        val conversation = b.conversation()
        b.runtime.groupChats.leave(b.identity, conversation)
        assertTrue(b.runtime.groupChats.messages.deleteGroup(b.identity, conversation) is Admission.Accepted)
        assertTrue(b.runtime.groupChats.views(b.identity).isEmpty())
        assertTrue(b.chat.messageDao().history(conversation).isEmpty())
        b.restart()
        settle()
        c.say("after")
        settle()
        assertTrue(b.runtime.groupChats.views(b.identity).isEmpty())
        assertTrue(b.chat.messageDao().history(conversation).isEmpty())
        assertEquals(GroupState.Left, storedState(b))
    }

    private fun storedState(node: Node) = GroupState.valueOf(node.chat.groupDao().groups(node.identity).single().state.name)

    // Codex review of 0.25.1

    /** The other members in the order their copies are handled. */
    private fun ordered(first: Node, second: Node) =
        if (first.identity < second.identity) first to second else second to first

    /**
     * A sends one text while the later member [c] has no link, restores the link, and resends after
     * eight days. [during] runs while the copy to the earlier member is being submitted.
     */
    private suspend fun laterCopyAfter(during: (a: Node, b: Node, c: Node, id: UUID) -> Unit) {
        val (a, x, y) = active()
        val (b, c) = ordered(x, y)
        val route = a.chat.transportDao().activeRoute(a.contactId(c))!!
        a.runtime.lifecycle.disconnect(a.contactId(c))
        network.links.links.removeAll { it.id.toString() == route.linkId }
        val id = a.say("hello")
        a.runtime.sync()
        take(a, b)
        a.chat.supportDatabase().execSQL("DELETE FROM route WHERE contactId = ?", arrayOf<Any>(a.contactId(c)))
        a.chat.supportDatabase().execSQL("DELETE FROM cleanup_task")
        a.route(c, UUID.randomUUID(), a.contactId(c))
        a.now += 8 * DAY_MS
        var done = false
        a.whileSubmitting = {
            if (!done) {
                done = true
                during(a, b, c, id)
            }
        }
        a.runtime.groupChats.messages.retry(a.identity, a.conversation(), id)
        a.whileSubmitting = null
        a.runtime.sync()
        assertTrue("the first copy was resent", done)
        val copy = a.chat.outboxDao().outboxDedupe(c.identity, "Message", id.toString())
        assertEquals("nothing may start for the other", 0, copy?.attemptCount ?: 0)
    }

    @Test
    fun aRetryDoesNotSendToAMemberWhoLeftMeanwhile() = runBlocking {
        laterCopyAfter { a, _, c, _ ->
            a.receive(c, ChatContent.GroupEnd(a.groupId(), ChatContent.GroupEnd.Kind.Leave))
        }
    }

    @Test
    fun aRetryDoesNotSendAfterThisUserLeftMeanwhile() = runBlocking {
        laterCopyAfter { a, _, _, _ -> a.runtime.groupChats.leave(a.identity, a.conversation()) }
    }

    @Test
    fun aRetryDoesNotSendToAMemberBlockedMeanwhile() = runBlocking {
        laterCopyAfter { a, _, c, _ -> a.block(c) }
    }

    @Test
    fun aRetryDoesNotSendAMessageDeletedMeanwhile() = runBlocking {
        laterCopyAfter { a, _, _, id ->
            a.runtime.groupChats.messages.delete(a.identity, a.conversation(), id, a.row("hello").localOrder)
        }
    }

    private fun Node.see(vararg rows: MessageEntity) = runtime.groupChats.messages.markShown(
        identity, conversation(), rows.mapTo(HashSet()) { UUID.fromString(it.messageId) },
        rows.mapTo(HashSet()) { it.localOrder },
    )

    @Test
    fun seeingOneSendersMessageDoesNotReadAnothersWithTheSameId() = runBlocking {
        val (a, b, c) = active()
        val id = b.say("from b")
        settle()
        c.say("from c", id = id)
        settle()
        assertEquals(2, a.view().unread)
        a.see(a.row("from b"))
        settle()
        assertEquals(1, a.view().unread)
        assertEquals(Evidence.Read, b.deliveries(id).getValue(a.identity).evidence)
        assertEquals(Evidence.PeerAccepted, c.deliveries(id).getValue(a.identity).evidence)
    }

    @Test
    fun aHeldTextPastItsSevenDaysIsNeverShown() = runBlocking {
        for (days in listOf(6, 8)) {
            val (a, b, c) = paired()
            a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "T$days")
            a.runtime.sync()
            val invite = take(a, c)
            // The text overtakes the proposal, so it is older than the group on this device.
            c.receive(a, ChatContent.GroupText(a.groupId(), "early", null))
            c.now += days * DAY_MS
            synchronized(network) { network.inboxes.getValue(c.endpoint).addAll(invite) }
            c.runtime.receive(0)
            b.runtime.sync()
            b.accept()
            b.runtime.sync()
            c.runtime.receive(0)
            // No upkeep has run on this device since the text arrived.
            c.accept()
            assertEquals(GroupState.Active, c.view().state)
            assertEquals("$days days", if (days < 7) listOf("early") else emptyList<String>(), c.texts())
        }
    }

    private fun Node.vote(decision: ChatContent.GroupVote.Decision): ChatContent.GroupVote {
        val group = chat.groupDao().groups(identity).single()
        return ChatContent.GroupVote(
            GroupDescriptor.of(group.creator, UUID.fromString(group.nonce), group.members.split(','))!!, decision,
        )
    }

    @Test
    fun repeatedAnswersNeverKeepALeaveFromCounting() = runBlocking {
        val (a, b, c) = active()
        val (sender, other) = if (a.view().createdByYou) c to a else a to c
        repeat(40) { b.receive(sender, b.vote(ChatContent.GroupVote.Decision.Accept)) }
        b.receive(sender, ChatContent.GroupEnd(b.groupId(), ChatContent.GroupEnd.Kind.Leave))
        assertEquals(listOf(sender.identity), b.lines())
        val id = b.say("after")
        settle()
        assertEquals(setOf(other.identity), b.deliveries(id).keys)
    }

    @Test
    fun aSecondTextUnderAHeldIdNeverReplacesIt() = runBlocking {
        val (a, b, _) = active()
        val id = UUID.randomUUID()
        a.receive(b, ChatContent.GroupText("5".repeat(64), "held first", null), id)
        a.receive(b, ChatContent.GroupText(a.groupId(), "changed", null), id)
        assertTrue(a.texts().isEmpty())
        // The same in a direct chat.
        a.chat.inTransaction {
            val result = a.chat.insertMessageIfAbsent(
                a.identity,
                IncomingMessage(
                    messageId = id.toString(), conversationId = a.conversationId(b).toString(),
                    senderIdentityId = b.identity, direction = Direction.Incoming, contentType = "text.v1",
                    content = "direct", contentDigest = "d", replyToId = null, senderTimestampMs = 1,
                    evidence = Evidence.PeerAccepted, sendStatus = null, retryable = false, failureReason = null,
                    acceptedAtMs = 1, updatedAtMs = 1,
                ),
            )
            assertFalse("$result", result is MessageInsertion.Inserted)
        }
    }

    @Test
    fun nothingQueuedForAGroupLeavesWhileGroupsAreOff() = runBlocking {
        val (a, b, c) = active()
        a.say("waiting")
        b.say("read me")
        settle()
        assertEquals(listOf("read me", "waiting"), a.texts().sorted())
        a.say("queued")
        a.read()
        suspend fun turn(on: Boolean) {
            a.runtime.shutdown()
            a.groups = on
            a.restart()
        }
        turn(false)
        val toB = sent(a, b)
        val toC = sent(a, c)
        repeat(3) {
            settle()
            a.now += 10 * 60_000
        }
        assertEquals(toB, sent(a, b))
        assertEquals(toC, sent(a, c))
        assertEquals(listOf("waiting"), b.texts().filter { it != "read me" })
        turn(true)
        repeat(3) {
            settle()
            a.now += 10 * 60_000
        }
        assertTrue("queued" in b.texts() && "queued" in c.texts())
    }

    @Test
    fun aReceiptForADeletedGroupMessageIsAlsoHeldWhileGroupsAreOff() = runBlocking {
        val (a, b, _) = active()
        val id = b.say("read and deleted")
        settle()
        a.read()
        val row = a.row("read and deleted")
        val deleted = a.runtime.groupChats.messages
            .delete(a.identity, a.conversation(), UUID.fromString(row.messageId), row.localOrder)
        assertTrue("$deleted", deleted is Admission.Accepted)
        suspend fun turn(on: Boolean) {
            a.runtime.shutdown()
            a.groups = on
            a.restart()
        }
        turn(false)
        val before = sent(a, b)
        repeat(3) {
            settle()
            a.now += 10 * 60_000
        }
        assertEquals("nothing says that it was read", before, sent(a, b))
        turn(true)
        settle()
        assertEquals(Evidence.Read, b.deliveries(id).getValue(a.identity).evidence)
    }

    @Test
    fun theUnreadCountIsRecountedAfterDeletingAnUnreadMessage() = runBlocking {
        val (a, b, _) = active()
        b.say("one")
        settle()
        a.read()
        b.say("two")
        settle()
        assertEquals(1, a.view().unread)
        val two = a.row("two")
        a.runtime.groupChats.messages.delete(a.identity, a.conversation(), UUID.fromString(two.messageId), two.localOrder)
        assertEquals(0, a.view().unread)
    }

}
