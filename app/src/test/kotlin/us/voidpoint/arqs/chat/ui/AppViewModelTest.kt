package us.voidpoint.arqs.chat.ui

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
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
}
