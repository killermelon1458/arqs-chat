package us.voidpoint.arqs.chat.contract

import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScenarioEngineTest {
    private val conversation = ConversationId(UUID(0, 1))
    private val contact = ContactView(
        ContactId(UUID(0, 2)), conversation, "Fixture", null, null, null,
        Trust.Verified, Route.Active, null, false, false,
    )

    @Test fun retryAndOutOfOrderEvidenceKeepOneStableMessage() = runBlocking {
        val fake = ScenarioEngine(contacts = listOf(contact))
        val send = SendText(UUID(0, 3), conversation, "hello", null)
        val id = MessageId(send.requestId)
        assertEquals(Admission.Accepted(id), fake.send(send))
        assertEquals(Admission.Accepted(id), fake.send(send))
        assertEquals(ErrorCode.Invalid, (fake.send(send.copy(text = "changed")) as Admission.Rejected).error.code)
        fake.setDelivery(conversation, id, Evidence.ServerAccepted, SendStatus.ConfirmationUnknown)
        assertEquals(Admission.Accepted(OperationId(id.value)), fake.submit(Command.RetryMessage(conversation, id)))
        fake.setDelivery(conversation, id, Evidence.Read, SendStatus.Settled)
        fake.setDelivery(conversation, id, Evidence.PeerAccepted, SendStatus.Settled)
        val page = (fake.history(conversation, HistoryWindow(null, 10)).first() as Load.Data).value
        assertEquals(id, page.messages.single().id)
        assertEquals(Evidence.Read, page.messages.single().evidence)
    }

    @Test fun cancelledPairingCannotBeApproved() = runBlocking {
        val fake = ScenarioEngine()
        val id = SessionId(UUID(0, 4))
        val handle = ReviewHandle(UUID(0, 5))
        fake.setPairing(PairingView(
            id, PairingMode.Combined, PairingRole.Responder, PairingStage.Review, null,
            "fixture-only", PairingSource.Paste, handle, Route.Pending, false,
        ))
        assertEquals(Admission.Accepted(Unit), fake.submit(Command.CancelPairing(id)))
        val approval = Command.ApprovePairing(id, handle, Verification.IndependentFingerprint, "fixture-only", null)
        assertEquals(ErrorCode.Cancelled, (fake.submit(approval) as Admission.Rejected).error.code)
        val view = (fake.pairing(id).first() as Load.Data).value
        assertNull(view.review)
    }

    @Test fun pagingUsesStableBeforeCursor() = runBlocking {
        val fake = ScenarioEngine(contacts = listOf(contact))
        val first = UUID(0, 6)
        fake.send(SendText(first, conversation, "first", null))
        fake.send(SendText(UUID(0, 7), conversation, "second", null))
        val page = (fake.history(conversation, HistoryWindow(null, 1)).first() as Load.Data).value
        fake.send(SendText(UUID(0, 8), conversation, "later", null))
        val next = (fake.history(conversation, HistoryWindow(page.nextBeforeOrder, 1)).first() as Load.Data).value
        assertEquals(MessageId(first), next.messages.single().id)
    }
}
