package us.voidpoint.arqs.chat.ui

import androidx.lifecycle.SavedStateHandle
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.fake.DemoEngine
import us.voidpoint.arqs.chat.ui.logic.*

private val conversation = ConversationId(UUID(0, 1))
private val contactId = ContactId(UUID(0, 2))

private fun contact(route: Route = Route.Active) = ContactView(
    contactId, conversation, "Peer", null, null, "AB CD", Trust.Verified, route, null, false, false,
)

private fun scenario(messages: Int = 0, route: Route = Route.Active) = ScenarioEngine(
    initialMessages = mapOf(
        conversation to (1..messages).map {
            Message(
                MessageId(UUID(1, it.toLong())), Direction.Incoming, "m$it", it.toLong(),
                java.time.Instant.EPOCH, null, null, null,
            )
        },
    ),
).also { it.setContact(contact(route)) }

private class CountingEngine(val base: ScenarioEngine) : ChatEngine by base {
    val commands = mutableListOf<Command<*>>()
    var sends = mutableListOf<SendText>()
    override suspend fun send(action: SendText): Admission<MessageId> {
        sends += action
        return base.send(action)
    }
    override suspend fun <T> submit(command: Command<T>): Admission<T> {
        commands += command
        return base.submit(command)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun repeatedSendTapsAdmitOneMessageAndClearTheDraft() = runTest(dispatcher) {
        val engine = CountingEngine(scenario())
        val model = AppViewModel(engine)
        model.edit(conversation, "hello", null)
        model.send(conversation)
        model.send(conversation)
        advanceUntilIdle()
        assertEquals(1, engine.sends.size)
        assertEquals("", model.composer(conversation).text)
        assertEquals(1, pagedHistory(engine, conversation, 1).first().messages.size)
    }

    @Test fun rejectedSendKeepsTheDraftAndReusesTheRequest() = runTest(dispatcher) {
        val engine = CountingEngine(scenario(route = Route.Disconnected))
        val model = AppViewModel(engine)
        model.edit(conversation, "keep me", null)
        model.send(conversation)
        advanceUntilIdle()
        model.send(conversation)
        advanceUntilIdle()
        assertEquals("keep me", model.composer(conversation).text)
        assertEquals(1, engine.sends.map { it.requestId }.toSet().size)
        assertNotNull(model.message)
    }

    @Test fun inviterDismissalMakesNoEngineCall() = runTest(dispatcher) {
        val engine = CountingEngine(scenario())
        val model = AppViewModel(engine)
        val view = PairingView(
            SessionId(UUID(0, 3)), PairingMode.Combined, PairingRole.Initiator, PairingStage.Review, null,
            "AB CD", PairingSource.Camera, ReviewHandle(UUID(0, 4)), Route.Missing, false,
        )
        model.dismissReview(view)
        advanceUntilIdle()
        assertTrue(engine.commands.isEmpty())
        assertEquals(view.review, model.pairingState(view.id).dismissedReview)
    }

    @Test fun replacementTargetsOnlyTheSameFingerprint() = runTest(dispatcher) {
        val engine = scenario()
        engine.setContact(
            contact().copy(id = ContactId(UUID(0, 7)), conversation = ConversationId(UUID(0, 8)), fingerprint = "EE"),
        )
        val model = AppViewModel(engine)
        assertEquals(listOf(contactId), model.contactsWith("AB CD").map { it.id })
        assertTrue(model.contactsWith("unknown").isEmpty())
        assertTrue(model.contactsWith(null).isEmpty())
    }

    @Test fun oversizedPairingDataNeverReachesTheEngine() = runTest(dispatcher) {
        val model = AppViewModel(scenario())
        model.import(ByteArray(16_385), PairingSource.File)
        assertNotNull(model.message)
        assertEquals(Screen.Conversations, model.screen)
    }

    @Test fun navigationBacksOutToTheList() {
        val model = AppViewModel(scenario())
        model.navigate(Screen.Settings)
        model.back()
        model.back()
        assertEquals(Screen.Conversations, model.screen)
    }

    @Test fun olderPagesStayContiguousAsMessagesArrive() = runTest(dispatcher) {
        val engine = scenario(messages = 120)
        assertEquals(50, pagedHistory(engine, conversation, 1).first().messages.size)
        val two = pagedHistory(engine, conversation, 2).first()
        assertEquals((21L..120L).toList().reversed(), two.messages.map { it.order })
        assertTrue(two.older)
        engine.send(SendText(UUID(0, 99), conversation, "new", null))
        val after = pagedHistory(engine, conversation, 2).first()
        assertEquals((22L..121L).toList().reversed(), after.messages.map { it.order })
        val all = pagedHistory(engine, conversation, 5).first()
        assertEquals(121, all.messages.size)
        assertFalse(all.older)
    }

    private fun invitation() =
        PairingBytes("FAKE-PAIRING-invitation-Combined-${UUID.randomUUID()}".toByteArray())

    private suspend fun AppViewModel.view(id: SessionId) = (engine.pairing(id).first() as Load.Data).value

    @Test fun responderApprovalExportsTheResponseAndTriesTheRoute() = runTest(dispatcher) {
        val model = AppViewModel(DemoEngine())
        model.import(invitation().copyBytes(), PairingSource.Camera)
        advanceUntilIdle()
        val id = (model.screen as Screen.Pairing).session
        val review = model.view(id)
        model.approve(review)
        advanceUntilIdle()
        assertNull(model.pairingState(id).exported)
        model.pairingState(id).choose(review.review, Verification.InPerson)
        model.approve(review)
        advanceUntilIdle()
        assertEquals(PairingStage.Paired, model.view(id).stage)
        assertNotNull(model.pairingState(id).exported)
        assertNull(model.message)
    }

    @Test fun inviterApprovesTheImportedResponse() = runTest(dispatcher) {
        val model = AppViewModel(DemoEngine())
        model.startPairing(PairingMode.Combined)
        advanceUntilIdle()
        val id = (model.screen as Screen.Pairing).session
        model.import("FAKE-PAIRING-response-Combined-x".toByteArray(), PairingSource.Camera)
        advanceUntilIdle()
        val review = model.view(id)
        assertEquals(PairingStage.Response, review.stage)
        model.pairingState(id).choose(review.review, Verification.TrustedChannel)
        model.approve(review)
        advanceUntilIdle()
        assertEquals(PairingStage.Paired, model.view(id).stage)
    }

    @Test fun startingAgainCancelsAnInvitationAwaitingReview() = runTest(dispatcher) {
        val model = AppViewModel(DemoEngine())
        model.startPairing(PairingMode.IdentityOnly)
        advanceUntilIdle()
        val first = model.openPairings.single()
        model.import("FAKE-PAIRING-response-IdentityOnly-x".toByteArray(), PairingSource.Camera)
        advanceUntilIdle()
        model.startPairing(PairingMode.Combined)
        advanceUntilIdle()
        assertEquals(PairingStage.Cancelled, model.view(first).stage)
        assertEquals(1, model.openPairings.size)
    }

    @Test fun pairingsAndNavigationSurviveRecreation() = runTest(dispatcher) {
        val engine = DemoEngine()
        val saved = SavedStateHandle()
        val model = AppViewModel(engine, saved)
        model.startPairing(PairingMode.Combined)
        advanceUntilIdle()
        model.back()
        model.import(invitation().copyBytes(), PairingSource.Camera)
        advanceUntilIdle()
        val responding = (model.screen as Screen.Pairing).session
        model.closePairing(responding)
        advanceUntilIdle()
        model.navigate(Screen.NewChat)

        val recreated = AppViewModel(engine, saved)
        assertEquals(Screen.NewChat, recreated.screen)
        assertEquals(2, recreated.openPairings.size)
        assertTrue(responding in recreated.openPairings)
        assertEquals("Resume review (Fake peer)", resumeLabel(recreated.view(responding)))
        // Nothing approved is remembered: the choice must be made again.
        assertNull(recreated.pairingState(responding).method(recreated.view(responding).review))
    }

    @Test fun aChoiceBelongsToTheReviewItWasMadeOn() {
        val state = PairingUiState()
        val first = ReviewHandle(UUID(0, 1))
        val second = ReviewHandle(UUID(0, 2))
        state.choose(first, Verification.IndependentFingerprint)
        state.type(first, "abcd")
        assertNull(state.method(second))
        assertEquals("", state.typed(second))
        state.choose(second, Verification.TrustedChannel)
        assertEquals("", state.typed(second))
        assertNull(state.method(first))
    }

    @Test fun textTypedDuringASendIsKept() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val base = scenario()
        val engine = object : ChatEngine by base {
            override suspend fun send(action: SendText): Admission<MessageId> {
                gate.await()
                return base.send(action)
            }
        }
        val model = AppViewModel(engine)
        model.edit(conversation, "first", null)
        model.send(conversation)
        advanceUntilIdle()
        model.edit(conversation, "first and more", null)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(" and more", model.composer(conversation).text)

        model.edit(conversation, "one", null)
        model.send(conversation)
        model.edit(conversation, "something else", null)
        advanceUntilIdle()
        assertEquals("something else", model.composer(conversation).text)
    }
}
