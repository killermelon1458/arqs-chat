package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** The group screens against the scripted engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class GroupScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val id = ConversationId(UUID.randomUUID())
    private val at = Instant.parse("2026-12-29T18:00:00Z")

    private fun contact(name: String, trust: Trust = Trust.Verified, support: GroupSupport = GroupSupport.Yes) =
        ContactView(
            ContactId(UUID.nameUUIDFromBytes(name.toByteArray())), ConversationId(UUID.nameUUIDFromBytes("c$name".toByteArray())),
            name, null, null, name.first().lowercase().repeat(64), trust, Route.Active, null, false, false,
        )

    private fun member(
        name: String, self: Boolean = false, answer: GroupAnswer = GroupAnswer.Accepted,
        requirement: GroupRequirement = GroupRequirement.Ready, creator: Boolean = false,
    ) = GroupMemberView(
        name.first().lowercase().repeat(64), if (self) null else contact(name).id.takeIf { requirement != GroupRequirement.NotPaired },
        name, null, self, creator, answer, requirement, false,
    )

    private fun group(
        state: GroupState, canAccept: Boolean = false, canSend: Boolean = state == GroupState.Active,
        members: List<GroupMemberView> = listOf(member("Me", self = true), member("Sam", creator = true), member("Kim")),
    ) = GroupView(id, "Trip", null, state, false, members, null, canAccept, false, 0, canSend = canSend, updatedAt = at)

    private fun line(
        text: String, order: Long, sender: String?, outgoing: Boolean = false, notice: MessageNotice? = null,
        deliveries: List<RecipientDelivery> = emptyList(), messageId: UUID = UUID.randomUUID(),
    ) = Message(
        MessageId(messageId), if (outgoing) Direction.Outgoing else Direction.Incoming, text, order, at, null,
        if (outgoing) Evidence.PeerAccepted else null, if (outgoing) SendStatus.Settled else null,
        sender = sender, deliveries = deliveries, notice = notice,
    )

    private fun show(engine: ChatEngine, screen: Screen): AppViewModel {
        val model = AppViewModel(engine)
        model.navigate(screen)
        compose.setContent {
            when (val current = model.screen) {
                is Screen.Group -> GroupScreen(model, current)
                is Screen.GroupDetails -> GroupDetailsScreen(model, current.id)
                is Screen.GroupSettings -> GroupSettingsScreen(model, current.id)
                is Screen.NewGroup -> NewGroupScreen(model, current.preselected)
                else -> ConversationsScreen(model)
            }
        }
        return model
    }

    @Test fun anInvitationShowsWhoIsInItAndWaitsForAChoice() {
        val engine = ScenarioEngine(groups = listOf(group(GroupState.Invited, canAccept = true)))
        show(engine, Screen.Group(id))
        compose.onNodeWithText("Kim").assertExists()
        compose.onNodeWithText("Sam · creator").assertExists()
        compose.onNodeWithText("Accept").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf<Command<*>>(Command.AcceptGroup(id)), engine.groupCommands)
    }

    @Test fun acceptIsOffUntilEveryoneIsPaired() {
        val members = listOf(
            member("Me", self = true), member("Sam", creator = true),
            member("Kim", requirement = GroupRequirement.NotPaired, answer = GroupAnswer.None),
        )
        show(ScenarioEngine(groups = listOf(group(GroupState.Invited, members = members))), Screen.Group(id))
        compose.onNodeWithText("No answer yet · You are not paired with them").assertExists()
        compose.onNodeWithText("Pair with them").assertExists()
        compose.onNodeWithText("Accept").performScrollTo().assertIsNotEnabled()
    }

    @Test fun messagesNameTheirWritersAndCountWhoHasThem() {
        val same = UUID.randomUUID()
        val deliveries = listOf(
            RecipientDelivery("s".repeat(64), "Sam", Evidence.Read, SendStatus.Settled, false),
            RecipientDelivery("k".repeat(64), "Kim", Evidence.ServerAccepted, SendStatus.Settled, false),
        )
        val history = listOf(
            line("From Sam", 1, "s".repeat(64), messageId = same),
            line("From Kim", 2, "k".repeat(64), messageId = same),
            line("", 3, "k".repeat(64), notice = MessageNotice.MemberLeft),
            line("Mine", 4, "m".repeat(64), outgoing = true, deliveries = deliveries),
        )
        val engine = ScenarioEngine(initialMessages = mapOf(id to history), groups = listOf(group(GroupState.Active)))
        show(engine, Screen.Group(id))
        compose.onNodeWithText("Sam").assertExists()
        compose.onNodeWithText("Kim left the group").assertExists()
        val line = compose.onNodeWithText("Read by Sam")
        line.assertHeightIsAtLeast(48.dp).assert(SemanticsMatcher("says that it opens a list") {
            it.config[SemanticsActions.OnClick].label == "Open the list of recipients"
        })
        line.performClick()
        compose.onNodeWithText("Read by 1").assertExists()
        compose.onNodeWithText("Not delivered to 1").assertExists()
        compose.onNodeWithText("Accepted by server").assertExists()
        // Files in groups have a switch of their own.
        val attach = compose.onNodeWithContentDescription("Attach a photo or file")
        if (BuildConfig.GROUP_FILES) attach.assertExists() else attach.assertDoesNotExist()
    }

    private fun person(name: String, evidence: Evidence, readAt: Long? = null, left: Boolean = false, status: SendStatus = SendStatus.Settled) =
        RecipientDelivery(name, name, evidence, status, left, readAt = readAt?.let(Instant::ofEpochMilli))

    private fun lineFor(vararg people: RecipientDelivery) = deliveryCount(line("x", 1, "me", outgoing = true, deliveries = people.toList()))

    @Test fun theLineNamesWhoHasReadIt() {
        fun people(count: Int, read: Int) = Array(count) {
            // The last one read it first.
            if (it < read) person("P$it", Evidence.Read, readAt = 1_000L - it) else person("P$it", Evidence.PeerAccepted)
        }
        for (others in listOf(2, 5, 15)) {
            assertEquals("Delivered to $others of $others", lineFor(*people(others, 0)))
            assertEquals("Read by P0", lineFor(*people(others, 1)))
            assertEquals("Read by P1 and P0", lineFor(*people(others, 2)))
            if (others > 3) assertEquals("Read by P2\u00A0+2", lineFor(*people(others, 3)))
            if (others > 2) assertEquals("Read by P${others - 2}\u00A0+${others - 2}", lineFor(*people(others, others - 1)))
            if (others > 2) assertEquals("Read by everyone", lineFor(*people(others, others)))
        }
        assertEquals("all of three", "Read by everyone", lineFor(*people(3, 3)))
        assertEquals("the only one", "Read by P0", lineFor(*people(1, 1)))
        fun named(name: String) = lineFor(person(name, Evidence.Read), person("A", Evidence.PeerAccepted), person("B", Evidence.PeerAccepted))
        for (name in listOf("everyone", "Kim +5", "Kim and Jo")) assertEquals("one with a name like several", "Read by “$name”", named(name))
        assertEquals("Read by Andy", named("Andy"))
        assertEquals("Read by “Kim' and 'Jo”", named("Kim” and “Jo"))
        assertEquals("Read by “Kim'\u00A0+5”", named("Kim”\u00A0+5"))
        assertEquals("nobody has it", "Delivered to 0 of 2", lineFor(person("A", Evidence.Queued), person("B", Evidence.ServerAccepted)))
    }

    @Test fun whoLeftDeclinedOrFailedIsStillSaidAndNeverCountsAsRead() {
        val read = Array(3) { person("P$it", Evidence.Read, readAt = 5L + it) }
        val declined = person("D", Evidence.Queued, status = SendStatus.Failed).copy(transfer = TransferState(TransferPhase.Cancelled, 0f, cancelled = Cancelled.ByThem))
        assertEquals("Read by P0\u00A0+2 · 1 left before it arrived", lineFor(*read, person("L", Evidence.ServerAccepted, left = true)))
        assertEquals("Read by P0\u00A0+2 · 1 failed", lineFor(*read, person("F", Evidence.Queued, status = SendStatus.Failed)))
        assertEquals("Read by P0\u00A0+2 · 1 declined or cancelled", lineFor(*read, declined))
        // Somebody without read receipts stays among those who have it.
        assertEquals("Read by P0\u00A0+2", lineFor(*read, person("Quiet", Evidence.PeerAccepted)))
    }

    @Test fun whatWasReadBeforeTimesWereKeptComesFirstInTheOrderOfTheMembers() {
        val people = arrayOf(person("New", Evidence.Read, readAt = 1), person("Old", Evidence.Read), person("Older", Evidence.Read), person("X", Evidence.PeerAccepted))
        assertEquals("Read by Old\u00A0+2", lineFor(*people))
        val groups = recipientGroups(line("x", 1, "me", outgoing = true, deliveries = people.toList()))
        assertEquals(listOf("Read by" to listOf("Old", "Older", "New"), "Delivered to" to listOf("X")), groups.map { it.first to it.second.map { p -> p.label } })
    }

    @Test fun longAndEqualNamesNeverHideHowMany() {
        val long = "Bartholomew Montgomery-Featherstonehaugh the Third"
        assertEquals("Read by Bartholomew Montgomery-F…\u00A0+2", lineFor(person(long, Evidence.Read), person("B", Evidence.Read), person("C", Evidence.Read), person("D", Evidence.PeerAccepted)))
        assertEquals("Read by Sam and Sam", lineFor(person("Sam", Evidence.Read), person("Sam", Evidence.Read)))
        val family = "👨‍👩‍👧"
        assertTrue(shortPerson(family.repeat(40)).removeSuffix("…").let { it.isNotEmpty() && it.length % family.length == 0 })
        assertEquals("Tirzah", shortPerson("Tirzah"))
        assertEquals("", shortPerson(""))
    }

    @Test fun theListOfSixteenOpensInLargeTextWithTheTimes() {
        val people = List(15) {
            if (it < 13) person("Reader $it", Evidence.Read, readAt = at.toEpochMilli() + it) else person("Other $it", Evidence.PeerAccepted)
        }
        val message = line("Mine", 1, "m".repeat(64), outgoing = true, deliveries = people)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 2f)) { MessageInfoDialog(message) {} }
        }
        compose.onNodeWithText("Read by 13").assertExists()
        assertEquals(13, compose.onAllNodesWithText("Read receipt arrived", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("Other 14").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Delivered to 2").assertExists()
    }

    @Test fun aFileShowsHowFarEachMemberIsAndOneCopyCanBePaused() {
        val sam = "s".repeat(64)
        val kim = "k".repeat(64)
        val active = TransferState(TransferPhase.Active, .4f)
        val file = line("trip.zip", 1, "m".repeat(64), outgoing = true, deliveries = listOf(
            RecipientDelivery(sam, "Sam", Evidence.PeerAccepted, SendStatus.Settled, false, TransferState(TransferPhase.Done, 1f)),
            RecipientDelivery(kim, "Kim", Evidence.Queued, SendStatus.Sending, false, active),
            RecipientDelivery("j".repeat(64), "Jo", Evidence.Queued, SendStatus.Failed, false, TransferState(TransferPhase.Cancelled, 0f, cancelled = Cancelled.ByThem)),
        )).copy(evidence = Evidence.Queued, sendStatus = SendStatus.Sending, attachment = Attachment("trip.zip", "application/zip", 9_000_000, true, transfer = active))
        val submitted = mutableListOf<Command<*>>()
        val scenario = ScenarioEngine(initialMessages = mapOf(id to listOf(file)), groups = listOf(group(GroupState.Active)))
        val engine = object : ChatEngine by scenario {
            override suspend fun <T> submit(command: Command<T>): Admission<T> {
                submitted += command
                return scenario.submit(command)
            }
        }
        show(engine, Screen.Group(id))
        compose.onNodeWithText("Sending, 40%.").assertExists()
        compose.onNodeWithText("Delivered to 1 of 3 · 1 declined or cancelled").performClick()
        compose.onNodeWithText("Delivered to 1").assertExists()
        compose.onNodeWithText("Not delivered to 2").assertExists()
        compose.onNodeWithText("Sending, 40%").assertExists()
        compose.onNodeWithText("Declined").assertExists()
        compose.onAllNodesWithText("Pause").onLast().performClick()
        compose.waitUntil(5_000) { submitted.any { it is Command.PauseFile } }
        assertEquals(kim, submitted.filterIsInstance<Command.PauseFile>().single().member)
    }

    @Test fun aGroupThatWasLeftIsReadOnlyAndCanBeDeleted() {
        val engine = ScenarioEngine(
            initialMessages = mapOf(id to listOf(line("Old news", 1, "s".repeat(64)))),
            groups = listOf(group(GroupState.Left)),
        )
        val model = show(engine, Screen.Group(id))
        compose.onNodeWithText("You left this group. It is read-only.").assertExists()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.onNodeWithContentDescription("Group settings").performClick()
        compose.onNodeWithText("Delete group").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        assertEquals(listOf<Command<*>>(Command.DeleteGroup(id)), engine.groupCommands)
        assertEquals(Screen.Conversations, model.screen)
    }

    @Test fun leavingAsksFirst() {
        val engine = ScenarioEngine(groups = listOf(group(GroupState.Active)))
        show(engine, Screen.GroupDetails(id))
        compose.onNodeWithText("Delete group").assertDoesNotExist()
        compose.onNodeWithText("Leave group").performScrollTo().performClick()
        assertEquals(emptyList<Command<*>>(), engine.groupCommands)
        compose.onNodeWithText("Leave").performClick()
        compose.waitForIdle()
        assertEquals(listOf<Command<*>>(Command.LeaveGroup(id)), engine.groupCommands)
    }

    @Test fun onlyEligibleContactsCanBePickedAndTwoAreNeeded() {
        val people = listOf(contact("Sam"), contact("Kim"), contact("Old"))
        val engine = ScenarioEngine(
            contacts = people, groupsAvailable = true,
            groupSupport = mapOf(
                people[0].id to GroupSupport.Yes, people[1].id to GroupSupport.Yes, people[2].id to GroupSupport.No,
            ),
        )
        val model = show(engine, Screen.NewGroup())
        compose.onNodeWithText("Their app needs an update.").assertExists()
        compose.onNodeWithText("Old").assertIsNotEnabled()
        compose.onNodeWithText("Sam").performClick()
        compose.onNodeWithText("Create group").assertIsNotEnabled()
        compose.onNodeWithText("Kim").performClick()
        compose.onNodeWithText("3 people including you: you, Kim, Sam").assertExists()
        compose.onNodeWithText("Create group").performClick()
        compose.waitForIdle()
        val created = engine.groupCommands.single() as Command.CreateGroup
        assertEquals(setOf(people[0].id, people[1].id), created.members.toSet())
        assertEquals(true, model.screen is Screen.Group)
    }

    @Test fun listTextAndWarnings() {
        val active = group(GroupState.Active)
        assertEquals("No messages yet", groupPreview(active))
        assertEquals("Group invitation", groupPreview(group(GroupState.Invited)))
        assertEquals("Everyone else has left.", groupBlockedText(active.copy(canSend = false, members = active.members.take(1))))
        assertEquals(listOf("Trip"), groupsEndedWith(listOf(active, group(GroupState.Left)), contact("Sam").id))
        assertEquals(emptyList<String>(), groupsEndedWith(listOf(active), contact("Nobody").id))
    }
}
