package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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

    private fun show(engine: ScenarioEngine, screen: Screen): AppViewModel {
        val model = AppViewModel(engine)
        model.navigate(screen)
        compose.setContent {
            when (val current = model.screen) {
                is Screen.Group -> GroupScreen(model, current)
                is Screen.GroupDetails -> GroupDetailsScreen(model, current.id)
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
        compose.onNodeWithText("Read by 1 of 2").performClick()
        compose.onNodeWithText("Sam: Read").assertExists()
        compose.onNodeWithText("Kim: Accepted by server").assertExists()
        compose.onNodeWithContentDescription("Attach a photo or file").assertDoesNotExist()
    }

    @Test fun aGroupThatWasLeftIsReadOnlyAndCanBeDeleted() {
        val engine = ScenarioEngine(
            initialMessages = mapOf(id to listOf(line("Old news", 1, "s".repeat(64)))),
            groups = listOf(group(GroupState.Left)),
        )
        val model = show(engine, Screen.Group(id))
        compose.onNodeWithText("You left this group. It is read-only.").assertExists()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.onNodeWithText("Trip").performClick()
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
