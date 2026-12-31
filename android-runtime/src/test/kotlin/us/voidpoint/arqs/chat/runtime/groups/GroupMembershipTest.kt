package us.voidpoint.arqs.chat.runtime.groups

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.GroupAnswer
import us.voidpoint.arqs.chat.contract.GroupRequirement
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.GroupDescriptor
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect
import us.voidpoint.arqs.chat.runtime.storage.GroupOutboundState
import us.voidpoint.arqs.chat.runtime.storage.RouteState

private const val DAY_MS = 24L * 3600 * 1000

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class GroupMembershipTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node(groups: Boolean = true) = Node(network, groups = groups).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private suspend fun settle(rounds: Int = 4, among: List<Node> = nodes) =
        repeat(rounds) { among.forEach { it.runtime.sync() } }

    /** Three installations, all paired with each other, that know each other's features. */
    private suspend fun three(): Triple<Node, Node, Node> {
        val a = node()
        val b = node()
        val c = node()
        connect(a, b)
        connect(a, c)
        connect(b, c)
        settle()
        return Triple(a, b, c)
    }

    private fun Node.views() = runtime.groupChats.views(identity)
    private fun Node.view(): GroupView = views().single()
    private fun Node.state() = view().state
    private fun Node.conversation() = view().conversation.value.toString()
    private fun Node.answerOf(peer: Node) = view().members.single { it.fingerprint == peer.identity }.answer

    private fun Node.create(vararg peers: Node, name: String? = "Trip", request: UUID = UUID.randomUUID()) =
        runtime.groupChats.create(identity, request, peers.map { contactId(it) }, name)

    private fun Node.accept() = runtime.groupChats.accept(identity, conversation())
    private fun Node.decline() = runtime.groupChats.decline(identity, conversation())
    private fun Node.cancel() = runtime.groupChats.cancel(identity, conversation())

    private fun assertAccepted(result: Admission<*>) = assertTrue("$result", result is Admission.Accepted<*>)

    private fun assertRefused(code: ErrorCode, result: Admission<*>) =
        assertEquals(code, (result as Admission.Rejected).error.code)

    private fun Node.unacknowledged() = chat.groupDao().pendingOutbound(identity)

    /** Takes the packets [from] has sent to [to] out of the relay, to deliver later or never. */
    private fun take(from: Node, to: Node) = synchronized(network) {
        val inbox = network.inboxes.getValue(to.endpoint)
        inbox.filter { it.packet.from == from.endpoint }.also { inbox.removeAll(it.toSet()) }
    }

    @Test
    fun aGroupBecomesActiveOnlyWhenEveryoneHasAnswered() = runBlocking {
        val (a, b, c) = three()
        val contacts = nodes.map { it.chat.installationDao().activeContacts().size }
        val links = network.links.links.size

        assertAccepted(a.create(b, c))
        assertEquals(GroupState.Waiting, a.state())
        settle()
        for (invitee in listOf(b, c)) {
            assertEquals(GroupState.Invited, invitee.state())
            assertEquals("Trip", invitee.view().title)
            assertTrue(invitee.view().canAccept)
            assertEquals(GroupAnswer.Accepted, invitee.answerOf(a))
        }
        assertEquals("nothing owed once acknowledged", emptyList<Any>(), a.unacknowledged())

        assertAccepted(b.accept())
        assertAccepted(b.accept())
        settle()
        assertEquals(GroupState.Waiting, a.state())
        assertEquals(GroupState.Waiting, b.state())
        assertEquals(GroupState.Invited, c.state())
        assertEquals("C heard B directly", GroupAnswer.Accepted, c.answerOf(b))

        assertAccepted(c.accept())
        settle()
        for (member in nodes) {
            assertEquals(GroupState.Active, member.state())
            assertEquals(emptyList<Any>(), member.unacknowledged())
            assertTrue(member.view().members.none { it.sending })
        }
        // No contact, link or direct message came of it.
        assertEquals(contacts, nodes.map { it.chat.installationDao().activeContacts().size })
        assertEquals(links, network.links.links.size)
        assertTrue(a.history(b).isEmpty() && b.history(a).isEmpty())
        assertTrue(nodes.all { n -> n.chat.installationDao().activeContacts().all { c ->
            n.chat.installationDao().conversation(c.conversationId)!!.unreadCount == 0
        } })
    }

    @Test
    fun repeatingACreationMakesNoSecondGroupAndAnotherOneHasAnotherId() = runBlocking {
        val (a, b, c) = three()
        val request = UUID.randomUUID()
        val first = a.create(b, c, request = request)
        val again = a.create(b, c, request = request)
        assertEquals((first as Admission.Accepted).value, (again as Admission.Accepted).value)
        settle()
        assertEquals(1, b.views().size)
        assertAccepted(a.create(b, c))
        settle()
        assertEquals(2, b.views().size)
        assertEquals(2, b.chat.groupDao().groups(b.identity).map { it.groupId }.toSet().size)
    }

    @Test
    fun creationNeedsContactsThatArePairedAndSayTheyHaveGroups() = runBlocking {
        val (a, b, c) = three()
        val old = node(groups = false)
        connect(a, old)
        settle()
        assertRefused(ErrorCode.Unsupported, a.create(b, old))
        assertRefused(ErrorCode.Invalid, a.create(b))
        assertRefused(ErrorCode.Invalid, a.create(b, b))
        assertRefused(ErrorCode.Oversize, a.create(b, c, name = "x".repeat(129)))
        a.runtime.lifecycle.setBlocked(a.contactId(c), true)
        assertRefused(ErrorCode.Blocked, a.create(b, c))
        assertTrue(a.views().isEmpty())
    }

    @Test
    fun anInvitationWaitsUntilTheMembersArePaired() = runBlocking {
        val a = node()
        val b = node()
        val c = node()
        connect(a, b)
        connect(a, c)
        settle()
        assertAccepted(a.create(b, c, name = null))
        settle()
        val before = b.view()
        assertFalse(before.canAccept)
        val unknown = before.members.single { it.fingerprint == c.identity }
        assertEquals(GroupRequirement.NotPaired, unknown.requirement)
        assertEquals("the name C publishes, as the creator knows it", "Peer name", unknown.invitedName)
        assertRefused(ErrorCode.VerificationRequired, b.accept())
        assertEquals("nothing is declined by itself", GroupState.Invited, b.state())
        assertEquals(GroupAnswer.None, a.answerOf(b))

        connect(b, c)
        settle()
        assertTrue(b.view().canAccept)
        assertAccepted(b.accept())
        assertAccepted(c.accept())
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Active })
    }

    @Test
    fun oneDeclineEndsTheSetupForEveryone() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        assertAccepted(c.accept())
        settle()
        assertAccepted(b.decline())
        settle()
        assertEquals(GroupState.Declined, b.state())
        assertEquals(GroupState.Cancelled, a.state())
        assertEquals(GroupState.Cancelled, c.state())
        assertEquals(GroupAnswer.Declined, a.answerOf(b))
        assertRefused(ErrorCode.Cancelled, b.accept())
        assertTrue(nodes.all { it.unacknowledged().isEmpty() })
    }

    @Test
    fun theCreatorCanCancelAndAnAcceptedMemberCanWithdraw() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        assertRefused(ErrorCode.Invalid, b.cancel())
        assertAccepted(a.cancel())
        assertAccepted(a.cancel())
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Cancelled })
        assertRefused(ErrorCode.Cancelled, b.accept())

        nodes.forEach { n -> n.chat.supportDatabase().execSQL("DELETE FROM group_chat") }
        nodes.forEach { n -> n.chat.supportDatabase().execSQL("DELETE FROM group_member") }
        a.create(b, c)
        settle()
        assertAccepted(b.accept())
        settle()
        assertAccepted(b.cancel())
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Cancelled })
        assertEquals(GroupAnswer.Cancelled, c.answerOf(b))
    }

    @Test
    fun aSetupExpiresAfterSevenDaysAndStaysExpired() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        assertAccepted(b.accept())
        settle()
        nodes.forEach { it.now += 7 * DAY_MS - 60_000 }
        settle()
        assertEquals(GroupState.Waiting, a.state())
        assertEquals(GroupState.Invited, c.state())
        nodes.forEach { it.now += 120_000 }
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Expired })
        assertRefused(ErrorCode.Expired, c.accept())
        assertRefused(ErrorCode.Invalid, a.cancel())
    }

    @Test
    fun answersSurviveProcessDeathBeforeAndAfterSending() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        a.restart()
        assertEquals(GroupState.Waiting, a.state())
        settle()
        assertAccepted(b.accept())
        b.restart()
        assertEquals(GroupState.Waiting, b.state())
        assertRefused(ErrorCode.Invalid, b.decline())
        // The relay keeps what was received but not acknowledged to it.
        c.loseAcks = true
        a.runtime.sync()
        b.runtime.sync()
        c.runtime.sync()
        c.restart()
        c.loseAcks = false
        settle()
        assertEquals(1, c.views().size)
        assertAccepted(c.accept())
        c.restart()
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Active })
        assertTrue(nodes.all { it.unacknowledged().isEmpty() })
    }

    @Test
    fun answersThatArriveBeforeTheInvitationAreKeptAndCountOnlyOnceItArrives() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        a.runtime.sync()
        val invitation = take(a, c)
        assertTrue(invitation.isNotEmpty())
        b.runtime.sync()
        assertAccepted(b.accept())
        settle()
        assertTrue("a vote alone offers nothing", c.views().isEmpty())

        synchronized(network) { network.inboxes.getValue(c.endpoint).addAll(invitation) }
        settle()
        assertEquals(GroupState.Invited, c.state())
        assertEquals(GroupAnswer.Accepted, c.answerOf(b))
        assertAccepted(c.accept())
        settle()
        assertTrue(nodes.all { it.state() == GroupState.Active })
    }

    @Test
    fun aLostAcknowledgementIsMadeUpWhenTheEventComesAgain() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        a.runtime.sync()
        b.runtime.sync()
        assertTrue(take(b, a).isNotEmpty())
        assertEquals(1, a.unacknowledged().count { it.recipientIdentityId == b.identity })

        nodes.forEach { it.now += 2 * 60_000 }
        // B's answer is traffic from B, which makes A send the unacknowledged invitation again.
        assertAccepted(b.accept())
        settle()
        assertEquals(emptyList<Any>(), a.unacknowledged())
        assertEquals(1, b.views().size)
    }

    @Test
    fun anEventWaitsForItsRouteAndNothingIsSentToABlockedMember() = runBlocking {
        val (a, b, c) = three()
        val route = a.chat.transportDao().activeRoute(a.contactId(c))!!
        a.chat.transportDao().updateRoute(route.copy(status = RouteState.Unavailable))
        network.links.links.removeAll { it.id.toString() == route.linkId }
        a.create(b, c)
        settle()
        assertTrue(c.views().isEmpty())
        assertTrue(a.view().members.single { it.fingerprint == c.identity }.sending)
        assertFalse(a.view().members.single { it.fingerprint == b.identity }.sending)

        a.chat.transportDao().updateRoute(route)
        network.links.links += us.voidpoint.arqs.chat.core.ports.RouteLink(
            UUID.fromString(route.linkId), a.endpoint, c.endpoint, true,
        )
        settle()
        assertEquals(GroupState.Invited, c.state())

        b.runtime.lifecycle.setBlocked(b.contactId(c), true)
        val sent = b.submitted.count { it.to == c.endpoint }
        assertAccepted(b.decline())
        settle()
        assertEquals("not even the refusal reaches them", sent, b.submitted.count { it.to == c.endpoint })
        assertEquals("C hears it from the creator's cancellation", GroupState.Cancelled, c.state())
    }

    @Test
    fun aBuildWithGroupsOffIgnoresThemAndSaysNothing() = runBlocking {
        val a = node()
        val b = node()
        val old = node(groups = false)
        connect(a, b)
        connect(a, old)
        connect(b, old)
        settle()
        assertFalse(a.chat.installationDao().contact(a.contactId(old))!!.features.orEmpty().contains("group1"))
        assertRefused(ErrorCode.Unsupported, old.create(a, b))

        // As if it had said it has groups: the invitation is consumed without effect.
        val contact = a.chat.installationDao().contact(a.contactId(old))!!
        a.chat.installationDao().updateContact(contact.copy(features = "group1"))
        a.create(b, old)
        settle()
        assertTrue(old.chat.groupDao().groups(old.identity).isEmpty())
        assertEquals(1, a.unacknowledged().count { it.recipientIdentityId == old.identity })
        assertEquals(GroupState.Waiting, a.state())
    }

    @Test
    fun trustMustStillHoldWhenTheLastAnswerArrives() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        assertAccepted(b.accept())
        settle()
        val dao = a.chat.installationDao()
        val contact = dao.contact(a.contactId(b))!!
        dao.updateContact(contact.copy(trust = us.voidpoint.arqs.chat.runtime.storage.Trust.ReplacementRequired))
        assertAccepted(c.accept())
        settle()
        assertEquals(GroupState.Waiting, a.state())
        assertEquals(GroupState.Active, c.state())

        dao.updateContact(contact)
        settle()
        assertEquals(GroupState.Active, a.state())
    }

    @Test
    fun privateNicknamesAreNeverSentAndANameIsChangedOnlyHere() = runBlocking {
        val a = node()
        val b = node()
        val c = node()
        connect(a, b)
        connect(a, c)
        settle()
        val dao = a.chat.installationDao()
        dao.updateContact(dao.contact(a.contactId(c))!!.copy(nickname = "my private name for them"))
        a.create(b, c, name = "  Week\u202Eend ")
        settle()
        assertEquals("Weekend", b.view().title)
        assertEquals("Peer name", b.view().members.single { it.fingerprint == c.identity }.invitedName)
        assertTrue(b.chat.groupDao().members(b.chat.groupDao().groups(b.identity).single().groupId)
            .none { it.invitedName == "my private name for them" })

        val sent = a.submitted.size + b.submitted.size
        assertAccepted(b.runtime.groupChats.rename(b.identity, b.conversation(), "Mine"))
        settle()
        assertEquals("Mine", b.view().title)
        assertEquals("Weekend", a.view().title)
        assertEquals(sent, a.submitted.size + b.submitted.size)
        assertAccepted(b.runtime.groupChats.rename(b.identity, b.conversation(), " "))
        assertEquals("Weekend", b.view().title)
    }

    @Test
    fun aRetrySendsAgainOnlyWhatWasNotAcknowledged() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        a.runtime.sync()
        assertTrue(take(a, b).isNotEmpty())
        c.runtime.sync()
        a.runtime.sync()
        assertEquals(listOf(b.identity), a.unacknowledged().map { it.recipientIdentityId })

        a.now += 2 * 60_000
        val toB = a.submitted.count { it.to == b.endpoint }
        val toC = a.submitted.count { it.to == c.endpoint }
        assertAccepted(a.runtime.groupChats.retry(a.identity, a.conversation()))
        a.runtime.sync()
        assertEquals(toB + 1, a.submitted.count { it.to == b.endpoint })
        assertEquals(toC, a.submitted.count { it.to == c.endpoint })
        settle()
        assertEquals(GroupState.Invited, b.state())
        assertTrue(a.unacknowledged().isEmpty())
    }

    // Events that a well-behaved build would not send.

    private val codec = createChatCodec()

    private fun Node.receive(sender: String, content: ChatContent, id: UUID = UUID.randomUUID()) {
        val event = ChatEvent(id, Instant.ofEpochMilli(now), content)
        val bytes = (codec.encode(event, CodecLimits(16_384, 4)) as CodecResult.Value).value
        chat.inTransaction {
            runtime.groupChats.receive(identity, sender, event, bytes, bytes.contentHashCode().toString() + id)
        }
    }

    private fun fake(index: Int) = "%064x".format(index)

    private fun accept(group: GroupDescriptor) = ChatContent.GroupVote(group, ChatContent.GroupVote.Decision.Accept)
    private fun declined(group: GroupDescriptor) = ChatContent.GroupVote(group, ChatContent.GroupVote.Decision.Decline)
    private fun leave(group: GroupDescriptor) = ChatContent.GroupEnd(group.groupId, ChatContent.GroupEnd.Kind.Leave)
    private fun ended(group: GroupDescriptor) = ChatContent.GroupEnd(group.groupId, ChatContent.GroupEnd.Kind.Cancel)

    private fun Node.stored(group: GroupDescriptor) = chat.groupDao().group(group.groupId)
    private fun Node.member(group: GroupDescriptor, who: String) =
        chat.groupDao().members(group.groupId).single { it.fingerprint == who }

    @Test
    fun onlyTheAuthenticatedSenderSpeaksForItself() {
        val me = node()
        val creator = fake(1)
        val other = fake(2)
        val third = fake(3)
        val stranger = fake(4)
        val group = GroupDescriptor.create(creator, listOf(creator, other, third, me.identity))!!

        me.receive(other, ChatContent.GroupInvite(group, null))
        me.receive(creator, ChatContent.GroupInvite(GroupDescriptor.create(creator, listOf(creator, other, third))!!, null))
        assertTrue(me.chat.groupDao().groups(me.identity).isEmpty())
        me.receive(creator, ChatContent.GroupInvite(group, null))
        me.receive(stranger, accept(group))
        me.receive(stranger, ended(group))
        me.receive(creator, declined(group))
        assertEquals(GroupOutboundState.Pending, me.chat.groupDao().pendingOutbound(me.identity).single().state)
        assertEquals("only the invitation was acknowledged", creator, me.unacknowledged().single().recipientIdentityId)
        assertEquals(null, me.member(group, other).decision)
        assertEquals(us.voidpoint.arqs.chat.runtime.storage.GroupState.Invited, me.stored(group)!!.state)
    }

    @Test
    fun aLeaveDuringSetupCountsAsAcceptanceAndAnEndAfterActivationOnlyRemovesItsSender() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        val group = a.chat.groupDao().groups(a.identity).single()
        val descriptor = GroupDescriptor.of(a.identity, UUID.fromString(group.nonce), group.members.split(','))!!

        // C's vote has not arrived at B, but C's later leave has.
        b.receive(c.identity, leave(descriptor))
        assertEquals(us.voidpoint.arqs.chat.runtime.storage.GroupState.Invited, b.stored(descriptor)!!.state)
        assertTrue(b.view().canAccept)
        assertAccepted(b.accept())
        assertEquals("A's acceptance came with the proposal, C's with leaving", GroupState.Active, b.state())
        assertEquals(GroupAnswer.Left, b.answerOf(c))

        // An end is final for its sender, and either kind means only that it has left.
        b.receive(c.identity, accept(descriptor))
        assertEquals(GroupAnswer.Left, b.answerOf(c))
        b.receive(a.identity, ended(descriptor))
        assertEquals(GroupState.Active, b.state())
        assertEquals(GroupAnswer.Cancelled, b.answerOf(a))
    }

    @Test
    fun aContradictionAfterActivationIsALeaveAndFinalStatesStayFinal() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        b.accept()
        c.accept()
        settle()
        val group = a.chat.groupDao().groups(a.identity).single()
        val descriptor = GroupDescriptor.of(a.identity, UUID.fromString(group.nonce), group.members.split(','))!!
        a.receive(b.identity, declined(descriptor))
        assertEquals(GroupState.Active, a.state())
        assertEquals(GroupAnswer.Left, a.answerOf(b))

        a.create(b, c, name = "Second")
        settle()
        val second = a.chat.groupDao().groups(a.identity).single { it.suggestedName == "Second" }
        val next = GroupDescriptor.of(a.identity, UUID.fromString(second.nonce), second.members.split(','))!!
        b.receive(c.identity, declined(next))
        b.receive(c.identity, accept(next))
        b.receive(a.identity, ChatContent.GroupInvite(next, "Again"))
        assertEquals(us.voidpoint.arqs.chat.runtime.storage.GroupState.Cancelled, b.stored(next)!!.state)
        assertEquals("Second", b.stored(next)!!.suggestedName)
    }

    @Test
    fun aDeclineThatArrivesFirstStillEndsTheSetup() {
        val me = node()
        val creator = fake(1)
        val other = fake(2)
        val group = GroupDescriptor.create(creator, listOf(creator, other, me.identity))!!
        me.receive(other, accept(group))
        me.receive(other, declined(group))
        me.receive(creator, ChatContent.GroupInvite(group, null))
        assertEquals(us.voidpoint.arqs.chat.runtime.storage.GroupState.Cancelled, me.stored(group)!!.state)
        assertTrue(me.chat.groupDao().staged(group.groupId).isEmpty())
    }

    @Test
    fun pendingSetupsAndEarlyEventsAreBounded() {
        val me = node()
        fun invite(creator: Int): GroupDescriptor {
            val group = GroupDescriptor.create(fake(creator), listOf(fake(creator), fake(100), me.identity))!!
            me.receive(fake(creator), ChatContent.GroupInvite(group, null))
            return group
        }
        repeat(9) { invite(1) }
        assertEquals(8, me.chat.groupDao().pending(me.identity).size)
        assertEquals(1, me.chat.installation()!!.groupRefusals)
        for (creator in 2..4) repeat(8) { invite(creator) }
        invite(5)
        assertEquals(32, me.chat.groupDao().pending(me.identity).size)
        assertEquals(2, me.chat.installation()!!.groupRefusals)

        fun early(sender: Int): String {
            val group = GroupDescriptor.create(fake(200), listOf(fake(200), fake(sender), me.identity))!!
            me.receive(fake(sender), accept(group))
            return group.groupId
        }
        repeat(9) { early(10) }
        assertEquals(8, me.chat.groupDao().allStaged(me.identity).size)
        for (sender in 11..13) repeat(8) { early(sender) }
        early(14)
        assertEquals(32, me.chat.groupDao().allStaged(me.identity).size)
        assertEquals(4, me.chat.installation()!!.groupRefusals)

        me.now += 7 * DAY_MS + 1
        me.runtime.groupChats.advance(me.identity)
        assertTrue(me.chat.groupDao().allStaged(me.identity).isEmpty())
        assertTrue(me.chat.groupDao().pending(me.identity).isEmpty())
    }

    // Codex review of 0.25.1

    @Test
    fun anEarlyVotePastItsSevenDaysNeverCounts() = runBlocking {
        for (days in listOf(6L, 8L)) {
            val (a, b, c) = three()
            a.create(b, c)
            a.runtime.sync()
            val invite = take(a, b)
            c.runtime.sync()
            c.accept()
            c.runtime.sync()
            b.runtime.sync()
            assertTrue(b.views().isEmpty())
            // No upkeep runs before the proposal and the answer.
            b.now += days * DAY_MS
            synchronized(network) { network.inboxes.getValue(b.endpoint).addAll(invite) }
            b.runtime.receive(0)
            assertAccepted(b.accept())
            assertEquals("$days days", if (days < 7) GroupState.Active else GroupState.Waiting, b.state())
        }
    }

    @Test
    fun repeatedAnswersNeverKeepACancelFromCounting() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        val group = b.chat.groupDao().groups(b.identity).single()
        val descriptor = GroupDescriptor.of(group.creator, UUID.fromString(group.nonce), group.members.split(','))!!
        repeat(40) { b.inject(c, ChatContent.GroupVote(descriptor, ChatContent.GroupVote.Decision.Accept)) }
        b.inject(c, ChatContent.GroupVote(descriptor, ChatContent.GroupVote.Decision.Decline))
        assertEquals(GroupState.Cancelled, b.state())
    }

    private fun Node.inject(sender: Node, content: ChatContent) {
        val id = UUID.randomUUID()
        val bytes = (createChatCodec().encode(ChatEvent(id, Instant.ofEpochMilli(now), content), CodecLimits(131_072, 4))
            as CodecResult.Value).value
        chat.inTransaction { runtime.groupChats.receive(identity, sender.identity, ChatEvent(id, Instant.ofEpochMilli(now), content), bytes, "d$id") }
    }


    @Test
    fun aClockSetAheadCancelsNothingAndOneThatStaysIsBelievedLater() = runBlocking {
        val (a, b, c) = three()
        a.create(b, c)
        settle()
        a.runtime.maintain()
        a.wallJump = 40 * DAY_MS
        a.runtime.maintain()
        assertEquals(GroupState.Waiting, a.state())
        a.wallJump = 0
        a.runtime.maintain()
        assertEquals("set right again", GroupState.Waiting, a.state())

        a.wallJump = 40 * DAY_MS
        a.runtime.maintain()
        a.now += DAY_MS / 2
        a.runtime.maintain()
        assertEquals(GroupState.Waiting, a.state())
        a.now += DAY_MS
        a.runtime.maintain()
        assertEquals(GroupState.Expired, a.state())
    }
}
