package us.voidpoint.arqs.chat.runtime.reactions

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ReactionsTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun node(reactions: Boolean = true) = Node(network, groups = true, reactions = reactions).also { nodes += it }

    private suspend fun settle(rounds: Int = 3) = repeat(rounds) { nodes.forEach { it.runtime.sync() } }

    private suspend fun two(second: Boolean = true): Pair<Node, Node> {
        val a = node()
        val b = node(second)
        connect(a, b)
        settle()
        return a to b
    }

    private fun Node.react(row: MessageEntity, emoji: String?) =
        runtime.reactions.react(identity, row.conversationId, UUID.fromString(row.messageId), row.localOrder, emoji)

    private fun ok(result: Admission<*>) = assertTrue("$result", result is Admission.Accepted<*>)
    private fun refused(code: ErrorCode, result: Admission<*>) = assertEquals(code, (result as Admission.Rejected).error.code)

    /** Who reacted with what to the message of this row. */
    private fun Node.shown(row: MessageEntity) =
        chat.reactionDao().shown(row.conversationId, listOf(row.messageId)).associate { it.reactor to it.emoji }

    private fun Node.row(peer: Node, text: String) = history(peer).single { it.content == text }

    private fun Node.receive(sender: Node, reaction: ChatContent.Reaction) = chat.inTransaction {
        runtime.reactions.receive(identity, chat.installationDao().contactByActiveIdentity(sender.identity)!!, reaction)
    }

    private fun packets(from: Node, to: Node) = from.submitted.count { it.to == to.endpoint }

    // Direct chats

    @Test fun aReactionIsSetReplacedAndRemovedOnBothSides() = runBlocking {
        val (a, b) = two()
        a.send(b, "hello")
        settle()
        val here = b.row(a, "hello")
        val there = a.row(b, "hello")
        ok(b.react(here, "👍"))
        settle()
        assertEquals(mapOf(b.identity to "👍"), a.shown(there))
        ok(b.react(here, "😂"))
        ok(a.react(there, "❤️"))
        settle()
        for ((node, row) in listOf(a to there, b to here)) {
            assertEquals(mapOf(a.identity to "❤️", b.identity to "😂"), node.shown(row))
        }
        ok(b.react(here, null))
        settle()
        assertEquals(mapOf(a.identity to "❤️"), a.shown(there))
        assertEquals("no line of its own", 1, a.history(b).size)
    }

    @Test fun ofSeveralWaitingChangesOnlyTheLastIsSent() = runBlocking {
        val (a, b) = two()
        a.send(b, "hello")
        settle()
        val here = b.row(a, "hello")
        val before = packets(b, a)
        for (emoji in listOf("👍", "😂", null, "😮")) ok(b.react(here, emoji))
        ok(b.react(here, "😮"))
        settle()
        assertEquals(1, packets(b, a) - before)
        assertEquals(mapOf(b.identity to "😮"), a.shown(a.row(b, "hello")))
        // The same when the first is already waiting for a retry.
        b.submitFailure = TransportFailure.Temporary
        ok(b.react(here, "👍"))
        b.runtime.drain()
        b.submitFailure = null
        ok(b.react(here, null))
        b.now += 60_000
        settle()
        assertTrue(a.shown(a.row(b, "hello")).isEmpty())
        assertEquals(0, b.chat.outboxDao().runnable(Long.MAX_VALUE, 10).size)
    }

    @Test fun aLateChangeUndoesNothing() = runBlocking {
        val (a, b) = two()
        val id = a.send(b, "hello")
        settle()
        val row = a.row(b, "hello")
        a.receive(b, ChatContent.Reaction(id, a.identity, null, 5))
        a.receive(b, ChatContent.Reaction(id, a.identity, "👍", 4))
        a.receive(b, ChatContent.Reaction(id, a.identity, "👍", 5))
        assertTrue(a.shown(row).isEmpty())
        a.receive(b, ChatContent.Reaction(id, a.identity, "😮", 6))
        assertEquals(mapOf(b.identity to "😮"), a.shown(row))
    }

    @Test fun onlyTheTwoPeopleOfAChatReactInItAndOnlyToItsMessages() = runBlocking {
        val (a, b) = two()
        val c = node()
        connect(a, c)
        settle()
        val id = a.send(b, "for b")
        settle()
        val row = a.row(b, "for b")
        // c names a message that is in another chat.
        a.receive(c, ChatContent.Reaction(id, a.identity, "👍", 1))
        // b names someone who is not in the chat, or a group it is not in.
        a.receive(b, ChatContent.Reaction(id, c.identity, "👍", 1))
        a.receive(b, ChatContent.Reaction(id, a.identity, "👍", 1, "3".repeat(64)))
        a.receive(b, ChatContent.Reaction(UUID.randomUUID(), a.identity, "👍", 1))
        assertTrue(a.shown(row).isEmpty())
        assertEquals("nothing is kept", 0, a.chat.reactionDao().held())
        assertNull(a.chat.reactionDao().reaction(a.conversationId(c).toString(), a.identity, id.toString(), c.identity))
    }

    @Test fun oneBeforeItsMessageWaitsForItWithinLimits() = runBlocking {
        val (a, b) = two()
        val id = UUID.randomUUID()
        a.receive(b, ChatContent.Reaction(id, b.identity, "👍", 1))
        assertEquals(1, a.chat.reactionDao().held())
        ok(
            b.runtime.outbound.send(
                SendText(id, ConversationId(b.conversationId(a)), "late", null),
            ),
        )
        settle()
        assertEquals(mapOf(b.identity to "👍"), a.shown(a.row(b, "late")))
        assertEquals(0, a.chat.reactionDao().held())

        repeat(HeldReactionLimits.PER_SENDER + 5) { a.receive(b, ChatContent.Reaction(UUID.randomUUID(), b.identity, "👍", 1)) }
        assertEquals(HeldReactionLimits.PER_SENDER, a.chat.reactionDao().held())
        a.now += HeldReactionLimits.RETENTION_MS + 1
        a.runtime.reactions.upkeep()
        assertEquals(0, a.chat.reactionDao().held())
        assertEquals("that of a message here stays", 1, a.shown(a.row(b, "late")).size)
    }

    @Test fun theyGoWithTheirMessageAndDoNotComeBack() = runBlocking {
        val (a, b) = two()
        val id = b.send(a, "hello")
        settle()
        val row = a.row(b, "hello")
        a.receive(b, ChatContent.Reaction(id, b.identity, "👍", 1))
        ok(a.runtime.lifecycle.deleteHistory(row.conversationId, row.messageId, row.localOrder))
        a.receive(b, ChatContent.Reaction(id, b.identity, "😂", 2))
        assertNull(a.chat.reactionDao().reaction(row.conversationId, b.identity, row.messageId, b.identity))
        refused(ErrorCode.Invalid, a.react(row, "👍"))
    }

    @Test fun whatIsRefusedHere() = runBlocking {
        val (a, b) = two(second = false)
        a.send(b, "hello")
        settle()
        val row = a.row(b, "hello")
        refused(ErrorCode.Unsupported, a.react(row, "👍"))
        refused(ErrorCode.Invalid, a.react(row, "no"))
        refused(ErrorCode.Invalid, a.react(row.copy(localOrder = 999), "👍"))
        refused(ErrorCode.Unsupported, b.react(b.row(a, "hello"), "👍"))
        b.receive(a, ChatContent.Reaction(UUID.fromString(row.messageId), a.identity, "👍", 1))
        assertTrue("a build without them keeps none", b.shown(b.row(a, "hello")).isEmpty())
    }

    @Test fun aBlockedPersonGetsAndGivesNone() = runBlocking {
        val (a, b) = two()
        b.send(a, "hello")
        settle()
        val row = a.row(b, "hello")
        a.runtime.lifecycle.setBlocked(a.contactId(b), true)
        val before = packets(a, b)
        refused(ErrorCode.Blocked, a.react(row, "👍"))
        ok(b.react(b.row(a, "hello"), "😂"))
        settle()
        assertEquals(before, packets(a, b))
        assertTrue(a.shown(row).isEmpty())
    }

    // Notifications

    @Test fun aReactionToAnOwnMessageGivesOneSilentNoticeAndNothingElse() = runBlocking {
        val (a, b) = two()
        a.send(b, "mine")
        b.send(a, "theirs")
        settle()
        a.runtime.notifications.publish()
        val conversation = a.conversationId(b).toString()
        val unread = a.chat.installationDao().conversation(conversation)!!
        a.sink.posted.clear()
        ok(b.react(b.row(a, "theirs"), "👍"))
        settle()
        assertTrue("not to their own message", a.sink.reactions.isEmpty())
        ok(b.react(b.row(a, "mine"), "👍"))
        settle()
        a.runtime.notifications.publish()
        assertEquals("Reacted 👍 to: mine", a.sink.reactions.single().text)
        assertTrue(a.sink.posted.isEmpty())
        val after = a.chat.installationDao().conversation(conversation)!!
        assertEquals(unread.unreadCount to unread.lastMessageAtMs, after.unreadCount to after.lastMessageAtMs)

        ok(b.react(b.row(a, "mine"), null))
        settle()
        assertTrue("taken back with the reaction", a.sink.shownReactions().isEmpty())

        a.chat.inTransaction {
            val row = a.chat.installation()!!
            a.chat.installationDao().updateInstallation(row.copy(notificationPreviews = false))
        }
        ok(b.react(b.row(a, "mine"), "😂"))
        settle()
        assertNull(a.sink.reactions.last().text)
        assertNull(a.sink.reactions.last().title)

        a.runtime.lifecycle.setMuted(a.contactId(b), true)
        a.runtime.notifications.publish()
        assertTrue(a.sink.shownReactions().isEmpty())
        val count = a.sink.reactions.size
        ok(b.react(b.row(a, "mine"), "😮"))
        settle()
        assertEquals("muted", count, a.sink.reactions.size)
    }

    // Groups

    private fun Node.view(): GroupView = runtime.groupChats.views(identity).single()
    private fun Node.group() = view().conversation.value.toString()
    private fun Node.groupRow(text: String) = chat.messageDao().history(group()).single { it.content == text }
    private fun Node.say(text: String): UUID {
        val id = UUID.randomUUID()
        ok(runtime.groupChats.messages.send(identity, SendText(id, view().conversation, text, null)))
        return id
    }

    private suspend fun active(): Triple<Node, Node, Node> {
        val a = node(); val b = node(); val c = node()
        connect(a, b); connect(a, c); connect(b, c)
        settle(4)
        ok(a.runtime.groupChats.create(a.identity, UUID.randomUUID(), listOf(a.contactId(b), a.contactId(c)), "Trip"))
        settle(4)
        for (node in listOf(b, c)) ok(node.runtime.groupChats.accept(node.identity, node.group()))
        settle(4)
        assertTrue(nodes.all { it.view().state == GroupState.Active && it.view().canReact })
        return Triple(a, b, c)
    }

    @Test fun everyMemberOfAGroupSeesWhoReacted() = runBlocking {
        val (a, b, c) = active()
        a.say("hello")
        settle()
        ok(b.react(b.groupRow("hello"), "👍"))
        ok(c.react(c.groupRow("hello"), "👍"))
        ok(a.react(a.groupRow("hello"), "😂"))
        settle()
        for (node in nodes) {
            assertEquals(
                mapOf(a.identity to "😂", b.identity to "👍", c.identity to "👍"), node.shown(node.groupRow("hello")),
            )
        }
        a.runtime.notifications.publish()
        assertTrue(a.sink.reactions.last().text!!.endsWith(" reacted 👍 to: hello"))
        assertEquals("Trip", a.sink.reactions.last().title)
        assertTrue("not told about someone else's message", b.sink.reactions.isEmpty())
        ok(b.react(b.groupRow("hello"), null))
        settle()
        assertEquals(setOf(a.identity, c.identity), c.shown(c.groupRow("hello")).keys)
        assertTrue("nothing is kept for sending", b.chat.reactionDao().owed().isEmpty())
    }

    @Test fun onlyMembersReactAndNobodyForAnother() = runBlocking {
        val (a, b, c) = active()
        val d = node()
        connect(a, d)
        settle()
        val id = a.say("hello")
        settle()
        val group = a.chat.groupDao().groups(a.identity).single().groupId
        val row = a.groupRow("hello")
        a.receive(d, ChatContent.Reaction(id, a.identity, "👍", 1, group))
        a.receive(b, ChatContent.Reaction(id, d.identity, "👍", 1, group))
        // Without the group's ID it means the direct chat, where there is no such message.
        a.receive(b, ChatContent.Reaction(id, a.identity, "👍", 1))
        assertTrue(a.shown(row).isEmpty())
        ok(c.runtime.groupChats.leave(c.identity, c.group()))
        settle()
        a.receive(c, ChatContent.Reaction(id, a.identity, "👍", 1, group))
        assertTrue("c has left", a.shown(row).isEmpty())
        refused(ErrorCode.Cancelled, c.react(c.groupRow("hello"), "👍"))
        val before = packets(b, c)
        ok(b.react(b.groupRow("hello"), "👍"))
        settle()
        assertEquals(mapOf(b.identity to "👍"), a.shown(row))
        assertEquals("nothing goes to who left", before, packets(b, c))
    }

    @Test fun aMemberWithoutALinkGetsItOnceThereIsOne() = runBlocking {
        val (a, b, c) = active()
        a.say("hello")
        settle()
        // b has no route to c.
        val route = b.chat.transportDao().activeRoute(b.contactId(c))!!
        b.chat.transportDao().updateRoute(route.copy(activeKey = null))
        ok(b.react(b.groupRow("hello"), "👍"))
        settle()
        assertEquals(mapOf(b.identity to "👍"), a.shown(a.groupRow("hello")))
        assertTrue(c.shown(c.groupRow("hello")).isEmpty())
        assertEquals(c.identity, b.chat.reactionDao().owed().single().owed)
        b.restart()
        b.chat.transportDao().updateRoute(route)
        settle()
        assertEquals(mapOf(b.identity to "👍"), c.shown(c.groupRow("hello")))
        assertTrue(b.chat.reactionDao().owed().isEmpty())
    }
}
