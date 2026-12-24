package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import java.util.UUID

/** Unreadable protected sessions are distinct from absent ones and are never discarded (step 4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingSessionRecoveryTest {
    private val alice = TestParty()
    private val bob = TestParty()

    @After fun tearDown() { alice.close(); bob.close() }

    private fun payload(party: TestParty, id: SessionId): ByteArray =
        party.chatStore.inTransaction { party.chatStore.pairingSessionDao().session(id.value.toString())!!.protectedPayload }

    private fun replacePayload(party: TestParty, id: SessionId, bytes: ByteArray) = party.chatStore.inTransaction {
        party.chatStore.pairingSessionDao().saveSession(PairingSessionEntity(id.value.toString(), bytes))
    }

    private fun reason(id: SessionId) =
        assertThrows(PairingSessionUnreadableException::class.java) { alice.coordinator.session(id) }.reason

    @Test
    fun absentSessionIsNullNotAnError() {
        assertNull(alice.coordinator.session(SessionId(UUID.randomUUID())))
    }

    @Test
    fun temporaryUnwrapFailureIsReportedPreservedAndRecoverable() {
        val session = alice.start(PairingMode.IdentityOnly)
        val before = payload(alice, session.id)
        alice.protector.unwrapFailure = false

        assertEquals(UnreadableSession.Unavailable, reason(session.id))
        val recovery = alice.coordinator.recoverPending()
        assertTrue(recovery.sessions.isEmpty())
        assertEquals(listOf(session.id), recovery.unreadable.map { it.sessionId })
        val error = alice.approveResult(session, bob).rejected()
        assertEquals(ErrorCode.KeyUnavailable, error.code)
        assertTrue(error.retryable)
        assertArrayEquals(before, payload(alice, session.id))

        alice.protector.unwrapFailure = null
        alice.restart()
        assertEquals(listOf(session.id), alice.coordinator.recoverPending().sessions.map { it.id })
    }

    @Test
    fun tamperedOrSwappedRowsAreRejectedByAssociatedData() {
        val first = alice.start(PairingMode.IdentityOnly)
        val second = alice.start(PairingMode.IdentityOnly)
        replacePayload(alice, first.id, payload(alice, second.id))

        assertEquals(UnreadableSession.KeyRejected, reason(first.id))
        assertEquals(PairingStage.IdentityOnly, alice.coordinator.session(second.id)!!.stage)
        assertEquals(1, alice.coordinator.recoverPending().unreadable.size)
    }

    @Test
    fun authenticatedRowWithWrongContentsIsCorrupt() {
        val first = alice.start(PairingMode.IdentityOnly)
        val second = alice.start(PairingMode.IdentityOnly)
        val aad = first.id.value.toString().toByteArray()
        replacePayload(alice, first.id, alice.protector.wrap("not a session".toByteArray(), aad))
        assertEquals(UnreadableSession.Corrupt, reason(first.id))

        // A well-formed session for another identifier, sealed under this row's identifier.
        val otherAad = second.id.value.toString().toByteArray()
        val otherText = alice.protector.unwrap(payload(alice, second.id), otherAad)
        replacePayload(alice, first.id, alice.protector.wrap(otherText, aad))
        assertEquals(UnreadableSession.Corrupt, reason(first.id))
        val failure = assertThrows(PairingSessionUnreadableException::class.java) { alice.coordinator.session(first.id) }
        assertTrue(failure.message!!.length < 80 && failure.cause == null)
    }

    @Test
    fun responseImportReportsUnavailablePendingExchangeAndSucceedsLater() {
        val start = alice.start(PairingMode.Combined)
        val response = bob.export(bob.approve(bob.import(alice.export(start)), alice))
        alice.protector.unwrapFailure = false
        val blocked = alice.coordinator.importPairing(response, PairingSource.Paste).rejected()
        assertEquals(ErrorCode.KeyUnavailable, blocked.code)

        alice.protector.unwrapFailure = null
        assertEquals(PairingStage.Response, alice.import(response).stage)
    }
}
