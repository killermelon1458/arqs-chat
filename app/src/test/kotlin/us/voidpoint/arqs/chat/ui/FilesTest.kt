package us.voidpoint.arqs.chat.ui

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

class FilesTest {
    private fun message(
        status: SendStatus?, evidence: Evidence?, refusal: FileRefusal? = null,
        direction: Direction = Direction.Outgoing,
    ) = Message(
        MessageId(UUID.randomUUID()), direction, "a.bin", 1, Instant.EPOCH, null, evidence, status,
        attachment = Attachment("a.bin", "a/b", 10, true, refusal),
    )

    @Test
    fun sendingCanBeCancelledOnlyWhileUndelivered() {
        assertTrue(canCancelFile(message(SendStatus.Queued, Evidence.Queued)))
        assertTrue(canCancelFile(message(SendStatus.Settled, Evidence.ServerAccepted)))
        assertFalse(canCancelFile(message(SendStatus.Settled, Evidence.PeerAccepted)))
        assertFalse(canCancelFile(message(SendStatus.Failed, Evidence.ServerAccepted)))
        assertFalse(canCancelFile(message(null, null, direction = Direction.Incoming)))
    }

    private fun transfer(phase: TransferPhase, direction: Direction, hold: TransferHold? = null, by: Cancelled? = null) =
        message(SendStatus.Sending, Evidence.Queued, direction = direction).let {
            it.copy(attachment = it.attachment!!.copy(transfer = TransferState(phase, 0.5f, hold, cancelled = by)))
        }

    @Test
    fun aTransferThatHasMovedEverythingIsNotSaidToBeComplete() {
        fun whole(direction: Direction, hold: TransferHold? = null) = transfer(TransferPhase.Active, direction, hold).let {
            it.copy(attachment = it.attachment!!.copy(transfer = TransferState(TransferPhase.Active, 1f, hold)))
        }
        assertEquals("Waiting for them to finish", attachmentNote(whole(Direction.Outgoing)))
        assertEquals("Checking file", attachmentNote(whole(Direction.Incoming)))
        assertEquals("Paused, 100%.", attachmentNote(whole(Direction.Incoming, TransferHold.ByYou)))
    }

    @Test
    fun eitherSideCancelsAnUnfinishedTransfer() {
        for (direction in Direction.entries) {
            for (hold in listOf(null) + TransferHold.entries) {
                assertTrue(canCancelFile(transfer(TransferPhase.Active, direction, hold)))
            }
            assertTrue(canCancelFile(transfer(TransferPhase.Offered, direction)))
            for (ended in listOf(TransferPhase.Done, TransferPhase.Failed, TransferPhase.Cancelled)) {
                assertFalse(canCancelFile(transfer(ended, direction)))
            }
        }
        assertEquals("Decline", cancelLabel(transfer(TransferPhase.Offered, Direction.Incoming)))
        assertEquals("Cancel", cancelLabel(transfer(TransferPhase.Offered, Direction.Outgoing)))
        assertEquals("Cancel", cancelLabel(transfer(TransferPhase.Active, Direction.Incoming)))
    }

    @Test
    fun bothChatsSayWhoCancelledAndOnlyTheSenderSendsAgain() {
        fun note(direction: Direction, by: Cancelled) =
            attachmentNote(transfer(TransferPhase.Cancelled, direction, by = by))
        assertEquals("Cancelled by you.", note(Direction.Outgoing, Cancelled.ByYou))
        assertEquals("You cancelled this download.", note(Direction.Incoming, Cancelled.ByYou))
        assertEquals("Cancelled by the other person.", note(Direction.Incoming, Cancelled.ByThem))
        assertEquals("Cancelled by the other person.", note(Direction.Outgoing, Cancelled.ByThem))
        assertEquals("You cancelled, but they already had the whole file.", note(Direction.Outgoing, Cancelled.ByYouTooLate))
        assertTrue(canSendAgain(transfer(TransferPhase.Cancelled, Direction.Outgoing)))
        assertFalse(canSendAgain(transfer(TransferPhase.Cancelled, Direction.Incoming)))
        assertFalse(canSendAgain(transfer(TransferPhase.Active, Direction.Outgoing)))
        assertNull(delivery(transfer(TransferPhase.Cancelled, Direction.Outgoing)))
    }

    @Test
    fun onlyTheOneWhoPausedCanResume() {
        val theirs = transfer(TransferPhase.Active, Direction.Incoming, TransferHold.ByThem)
        assertFalse(canResumeFile(theirs))
        assertTrue(canPauseFile(theirs))
        for (mine in listOf(TransferHold.ByYou, TransferHold.ByBoth)) {
            assertTrue(canResumeFile(transfer(TransferPhase.Active, Direction.Incoming, mine)))
            assertFalse(canPauseFile(transfer(TransferPhase.Active, Direction.Incoming, mine)))
        }
    }

    @Test
    fun cancellingASettledFileWarnsTheServerAlreadyHasIt() {
        assertEquals("The server already has this file, so it may still arrive.",
            cancelFileAlreadyAcceptedNotice(message(SendStatus.Waiting, Evidence.ServerAccepted)))
        assertNull(cancelFileAlreadyAcceptedNotice(message(SendStatus.Sending, Evidence.Queued)))
        assertNull(cancelFileAlreadyAcceptedNotice(message(SendStatus.Queued, Evidence.Queued)))
    }

    @Test
    fun attachButtonStaysTappableWhenPeerCannotReceiveFiles() {
        assertTrue(attachDisabledButTappable(allowed = true, acceptsFiles = false))
        assertFalse(attachDisabledButTappable(allowed = true, acceptsFiles = true))
        assertFalse(attachDisabledButTappable(allowed = false, acceptsFiles = false))
        assertFalse(attachDisabledButTappable(allowed = false, acceptsFiles = true))
    }

    @Test
    fun refusalsAndProgressAreStated() {
        assertEquals("Sending...", attachmentNote(message(SendStatus.Sending, Evidence.Queued)))
        assertNull(attachmentNote(message(SendStatus.Settled, Evidence.PeerAccepted)))
        assertTrue(attachmentNote(message(SendStatus.Failed, Evidence.ServerAccepted, FileRefusal.NoSpace))!!
            .contains("space"))
        assertTrue(attachmentNote(message(null, null, FileRefusal.Quota, Direction.Incoming))!!
            .startsWith("Not saved"))
    }

    @Test
    fun imagesAreRecognisedByContentAndBounded() {
        assertTrue(looksLikeImage(byteArrayOf(-1, -40, -1, 0)))
        assertTrue(looksLikeImage("RIFF0000WEBPxx".toByteArray()))
        assertTrue(looksLikeImage("GIF89a".toByteArray()))
        assertTrue(looksLikeImage(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray()))
        assertFalse(looksLikeImage(byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()))
        assertFalse(looksLikeImage(ByteArray(0)))
        assertTrue(imageBoundsAllowed(4000, 3000))
        assertFalse(imageBoundsAllowed(20_000, 1))
        assertFalse(imageBoundsAllowed(16_000, 16_000))
    }

    @Test
    fun aReusedIdStillGivesDistinctListKeys() {
        val sent = message(SendStatus.Queued, Evidence.Queued)
        val received = sent.copy(direction = Direction.Incoming)
        assertTrue(messageKey(sent) != messageKey(received))
    }

    @Test
    fun longNamesKeepTheirExtensionOnScreen() {
        val shown = shortName("a".repeat(200) + ".exe")
        assertTrue(shown.length <= 80 && shown.endsWith(".exe"))
        assertEquals("a.exe", shortName("a.exe"))
    }

    @Test
    fun sizesNameTheirCause() {
        assertEquals("1.5 KB", formatSize(1536))
        assertTrue(tooLargeText(FileAllowance(100, FileLimitCause.Storage)).contains("free space"))
    }
}
