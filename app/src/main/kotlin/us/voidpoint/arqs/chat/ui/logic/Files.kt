package us.voidpoint.arqs.chat.ui.logic

import java.util.Locale
import us.voidpoint.arqs.chat.contract.Cancelled
import us.voidpoint.arqs.chat.contract.Attachment
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.FileAllowance
import us.voidpoint.arqs.chat.contract.FileLimitCause
import us.voidpoint.arqs.chat.contract.FileRefusal
import us.voidpoint.arqs.chat.contract.Message
import us.voidpoint.arqs.chat.contract.SendStatus
import us.voidpoint.arqs.chat.contract.TransferState
import us.voidpoint.arqs.chat.contract.RecipientDelivery
import us.voidpoint.arqs.chat.contract.TransferHold
import us.voidpoint.arqs.chat.contract.TransferPhase

fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
}

private const val SHOWN_CHARS = 80
private const val SHOWN_END = 24

/** Shortens the middle of a long name, so that its extension stays visible. */
fun shortName(name: String): String {
    if (name.length <= SHOWN_CHARS) return name
    var head = name.take(SHOWN_CHARS - SHOWN_END - 1)
    var tail = name.takeLast(SHOWN_END)
    if (head.last().isHighSurrogate()) head = head.dropLast(1)
    if (tail.first().isLowSurrogate()) tail = tail.drop(1)
    return "$head\u2026$tail"
}

/** Says which input set the limit. */
fun tooLargeText(allowance: FileAllowance): String {
    val cause = when (allowance.cause) {
        FileLimitCause.PacketLimit -> "the server's message size limit"
        FileLimitCause.Memory -> "what this device can hold in memory"
        FileLimitCause.Storage -> "the free space on this device"
    }
    return "That file is too large. The largest that can be sent now is ${formatSize(allowance.maxBytes)}, " +
        "because of $cause."
}

fun fileErrorText(code: ErrorCode): String? = when (code) {
    ErrorCode.Unsupported -> "The other person's app cannot receive files yet."
    ErrorCode.RateLimited -> "Too many files are waiting for this contact. Wait until one is delivered, or cancel one."
    ErrorCode.Oversize -> "That file is too large."
    ErrorCode.StorageUnavailable -> "There is not enough free space, or storage could not be written."
    else -> null
}

/** PNG, JPEG, WebP, GIF or HEIC, identified from the content and never from the name or declared type. */
fun looksLikeImage(bytes: ByteArray): Boolean {
    fun matches(offset: Int, vararg values: Int) = bytes.size >= offset + values.size &&
        values.indices.all { bytes[offset + it] == values[it].toByte() }
    // HEIC and HEIF are ISO files told apart by their brand; a device that cannot decode one shows a file.
    val heif = matches(4, 0x66, 0x74, 0x79, 0x70) && bytes.size >= 12 &&
        String(bytes, 8, 4, Charsets.US_ASCII) in setOf("heic", "heix", "heim", "heis", "mif1", "msf1", "hevc", "avif")
    val gif = matches(0, 0x47, 0x49, 0x46, 0x38)
    return heif || gif || matches(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) || matches(0, 0xFF, 0xD8, 0xFF) ||
        (matches(0, 0x52, 0x49, 0x46, 0x46) && matches(8, 0x57, 0x45, 0x42, 0x50))
}

/** A TIFF file, which most raw photos are, or one of the other raw formats. */
fun looksLikeRaw(bytes: ByteArray): Boolean = String(bytes, Charsets.ISO_8859_1).let { start ->
    listOf("II*\u0000", "MM\u0000*", "II+\u0000", "MM\u0000+", "IIU\u0000", "IIRO", "IIRS", "MMOR", "FUJIFILMCCD-RAW", "FOVb", "\u0000MRM")
        .any { start.startsWith(it) } || start.startsWith("ftypcrx ", 4)
}

private val RAW_NAMES = setOf(
    "dng", "nef", "nrw", "cr2", "cr3", "crw", "arw", "sr2", "srf", "srw", "raf", "orf", "rw2", "rwl", "pef", "x3f", "3fr", "fff", "iiq",
    "erf", "mrw", "dcr", "kdc", "gpr", "mef", "mos",
)

/** Whether [name] ends as cameras name their raw photos, which hold where they were taken. */
fun isRawPhotoName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in RAW_NAMES

/** A raw photo in the one format whose picture is shown. */
fun isRawName(name: String): Boolean = name.endsWith(".dng", ignoreCase = true)

/**
 * Everything has been sent or has arrived, but the transfer is not finished: the receiver still
 * checks the file, and the sender waits to be told that it did.
 */
fun endingText(sending: Boolean): String = if (sending) "Waiting for them to finish" else "Checking file"

/** The line under a file, or null when nothing needs saying. */
fun attachmentNote(message: Message): String? {
    val attachment: Attachment = message.attachment ?: return null
    val outgoing = message.direction == Direction.Outgoing
    attachment.transfer?.let { transfer ->
        if (outgoing && message.deliveries.isNotEmpty()) return groupFileText(transfer)
        val percent = (transfer.fraction * 100).toInt()
        return when (transfer.phase) {
            TransferPhase.Offered -> when {
                transfer.hold == TransferHold.WaitingForWifi ->
                    if (outgoing) "Waiting for Wi-Fi: over your mobile data limit."
                    else "Waiting for Wi-Fi. It downloads by itself."
                transfer.hold == TransferHold.TheyWaitForWifi -> "The sender is waiting for Wi-Fi."
                outgoing -> "Waiting for them to download it."
                transfer.hold == TransferHold.Queued -> "Waiting for other downloads. It starts by itself."
                else -> "Not downloaded yet."
            }
            TransferPhase.Active -> when (transfer.hold) {
                null -> if (transfer.fraction >= 1f) endingText(outgoing) else
                    if (outgoing) "Sending, $percent%." else "Receiving, $percent%."
                TransferHold.Queued -> "Waiting for other downloads."
                TransferHold.WaitingForWifi -> "Waiting for Wi-Fi: over your mobile data limit, $percent%. It goes on by itself, " +
                    "though Android may delay it while the app is closed."
                TransferHold.TheyWaitForWifi -> "The sender is waiting for Wi-Fi, $percent%."
                TransferHold.ByYou -> "Paused, $percent%."
                TransferHold.ByBoth -> "Paused by both of you, $percent%. Each of you has to resume."
                TransferHold.ByThem -> "Paused by the other person, $percent%."
                TransferHold.Stalled ->
                    "Paused, $percent%. The other device keeps asking for the same parts." +
                        transfer.retryAt?.let { " Trying again at ${timeText(it)}." }.orEmpty()
                TransferHold.TheyStalled -> "Paused by the other device at its resend limit, $percent%. It tries again by itself."
            }
            TransferPhase.Done -> null
            TransferPhase.Failed -> if (outgoing) "Not delivered." else "The download failed."
            TransferPhase.Cancelled -> when (transfer.cancelled) {
                Cancelled.ByYou -> if (outgoing) "Cancelled by you." else "You cancelled this download."
                Cancelled.ByThem -> "Cancelled by the other person."
                Cancelled.ByYouTooLate -> "You cancelled, but they already had the whole file."
                null -> "Cancelled."
            }
        }
    }
    return when (attachment.refusal) {
        FileRefusal.NoSpace ->
            if (outgoing) "The other device did not have enough space." else "Not saved: not enough free space."
        FileRefusal.Quota ->
            if (outgoing) {
                "The other device has reached its limit for received files."
            } else {
                "Not saved: the limit for received files is reached. Delete some files to make room."
            }
        null -> when {
            !outgoing -> null
            message.evidence == Evidence.PeerAccepted || message.evidence == Evidence.Read -> null
            message.sendStatus == SendStatus.Queued || message.sendStatus == SendStatus.Sending -> "Sending..."
            message.sendStatus == SendStatus.Waiting -> "Waiting to send..."
            message.sendStatus == SendStatus.Failed -> "Not delivered."
            else -> null
        }
    }
}

fun sendingInProgress(message: Message): Boolean = message.attachment != null &&
    message.direction == Direction.Outgoing &&
    (message.sendStatus == SendStatus.Queued || message.sendStatus == SendStatus.Sending)

/**
 * Either side can stop a transfer until it has ended. A file sent in one packet can only be stopped
 * by its sender, until it is delivered.
 */
fun canCancelFile(message: Message): Boolean {
    val attachment = message.attachment ?: return false
    attachment.transfer?.let { return it.phase == TransferPhase.Offered || it.phase == TransferPhase.Active }
    return message.direction == Direction.Outgoing && message.sendStatus != SendStatus.Failed &&
        message.evidence != Evidence.PeerAccepted && message.evidence != Evidence.Read
}

fun cancelLabel(message: Message): String = when {
    message.attachment?.transfer == null -> "Cancel sending"
    message.direction == Direction.Incoming && message.attachment?.transfer?.phase == TransferPhase.Offered &&
        message.attachment?.transfer?.hold.let { it == null || it == TransferHold.TheyWaitForWifi } -> "Decline"
    else -> "Cancel"
}

/**
 * A send that was cancelled or failed can be offered again, as a new transfer. In a group it goes to
 * those who did not get it, once nothing of the first is under way any more.
 */
fun canSendAgain(message: Message): Boolean = message.direction == Direction.Outgoing &&
    message.attachment?.transfer?.phase.let {
        it == TransferPhase.Cancelled || it == TransferPhase.Failed ||
            it == TransferPhase.Done && message.deliveries.any { one -> one.transfer?.phase == TransferPhase.Failed }
    }

private fun percent(transfer: TransferState) = (transfer.fraction * 100).toInt()

/** The line in the bubble of an own file in a group; who has it is told below the bubble. */
fun groupFileText(transfer: TransferState): String? = when (transfer.phase) {
    TransferPhase.Offered -> if (transfer.hold == TransferHold.ByYou) "Paused." else "Waiting for the others to download it."
    TransferPhase.Active -> when (transfer.hold) {
        null, TransferHold.Queued -> "Sending, ${percent(transfer)}%."
        TransferHold.WaitingForWifi -> "Waiting for Wi-Fi: over your mobile data limit, ${percent(transfer)}%. It goes on by itself."
        TransferHold.ByYou, TransferHold.ByBoth -> "Paused, ${percent(transfer)}%."
        else -> "Paused on the other side, ${percent(transfer)}%."
    }
    TransferPhase.Done -> null
    TransferPhase.Failed -> "Not delivered."
    TransferPhase.Cancelled -> if (transfer.cancelled == Cancelled.ByThem) "Declined." else "Cancelled by you."
}

/** How one member's copy stands, for Message info; null once it has arrived. */
fun copyText(transfer: TransferState): String? = when (transfer.phase) {
    TransferPhase.Offered -> when (transfer.hold) {
        TransferHold.ByYou -> "Paused by you"
        TransferHold.Queued -> "Waiting for its turn"
        else -> "Not downloaded yet"
    }
    TransferPhase.Active -> when (transfer.hold) {
        null, TransferHold.Queued -> "Sending, ${percent(transfer)}%"
        TransferHold.WaitingForWifi -> "Waiting for Wi-Fi, ${percent(transfer)}%"
        TransferHold.ByYou -> "Paused by you, ${percent(transfer)}%"
        TransferHold.ByThem, TransferHold.ByBoth -> "Paused by them, ${percent(transfer)}%"
        else -> "Paused at the resend limit, ${percent(transfer)}%. It tries again by itself"
    }
    TransferPhase.Done -> null
    TransferPhase.Failed -> "Failed"
    TransferPhase.Cancelled -> when (transfer.cancelled) {
        Cancelled.ByThem -> "Declined"
        Cancelled.ByYouTooLate -> "Cancelled, but they already had the whole file"
        else -> "Cancelled by you"
    }
}

fun canPauseFile(message: Message): Boolean = message.attachment?.transfer
    ?.let { it.phase == TransferPhase.Active && it.hold != TransferHold.ByYou && it.hold != TransferHold.ByBoth } == true

fun canResumeFile(message: Message): Boolean = message.attachment?.transfer
    ?.let { it.hold == TransferHold.ByYou || it.hold == TransferHold.ByBoth || it.hold == TransferHold.Stalled } == true

/** Cancelling cannot recall a file the server has already accepted; it may still arrive. */
fun cancelFileAlreadyAcceptedNotice(message: Message): String? =
    if (message.attachment != null && message.attachment?.transfer == null &&
        message.direction == Direction.Outgoing && message.evidence == Evidence.ServerAccepted)
        "The server already has this file, so it may still arrive."
    else null

/** The attach button looks disabled but still handles taps: sending is allowed, but the peer cannot receive files yet. */
fun attachDisabledButTappable(allowed: Boolean, acceptsFiles: Boolean): Boolean =
    allowed && !acceptsFiles

enum class CopyAction { Pause, Resume, Cancel }

/** What the sender can do about one member's copy, whatever the others do. */
fun copyActions(one: RecipientDelivery): List<CopyAction> {
    val transfer = one.transfer ?: return emptyList()
    if (one.leftBeforeArrival || transfer.phase != TransferPhase.Offered && transfer.phase != TransferPhase.Active) return emptyList()
    val paused = transfer.hold == TransferHold.ByYou || transfer.hold == TransferHold.ByBoth
    return listOf(if (paused) CopyAction.Resume else CopyAction.Pause, CopyAction.Cancel)
}
