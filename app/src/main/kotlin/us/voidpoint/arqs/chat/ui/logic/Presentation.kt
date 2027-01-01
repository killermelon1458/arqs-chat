package us.voidpoint.arqs.chat.ui.logic

import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import us.voidpoint.arqs.chat.contract.TransferPhase
import us.voidpoint.arqs.chat.contract.*

enum class DeliveryMark { Pending, Sent, Delivered, Read, Failed, Unconfirmed }

data class Delivery(val mark: DeliveryMark, val label: String)

/** Null for incoming messages. Authenticated delivery or read evidence outranks an earlier failure or timeout. */
fun delivery(direction: Direction, evidence: Evidence?, status: SendStatus?): Delivery? = when {
    direction == Direction.Incoming -> null
    evidence == Evidence.Read -> Delivery(DeliveryMark.Read, "Read")
    evidence == Evidence.PeerAccepted -> Delivery(DeliveryMark.Delivered, "Delivered")
    status == SendStatus.Failed -> Delivery(DeliveryMark.Failed, "Failed")
    status == SendStatus.ConfirmationUnknown -> Delivery(DeliveryMark.Unconfirmed, "Delivery unconfirmed")
    evidence == Evidence.ServerAccepted -> Delivery(DeliveryMark.Sent, "Accepted by server")
    status == SendStatus.Waiting -> Delivery(DeliveryMark.Pending, "Waiting to send")
    else -> Delivery(DeliveryMark.Pending, "Sending")
}

/** A cancelled transfer says so in words; it is not a delivery failure. */
fun delivery(message: Message) =
    if (message.attachment?.transfer?.phase == TransferPhase.Cancelled) null
    else delivery(message.direction, message.evidence, message.sendStatus)

enum class RouteHelp { None, FixLink, Unblock, ReviewTrust }

/** [allowed] is for texts; [live] also for files and retries, which need the link now. */
data class SendGate(
    val allowed: Boolean, val reason: String?, val help: RouteHelp = RouteHelp.None, val live: Boolean = allowed,
)

/** Temporary server loss does not block sending: an authorized route still queues. */
fun sendGate(trust: Trust, route: Route, blocked: Boolean): SendGate = when {
    blocked -> SendGate(false, "You blocked this contact. Unblock to send.", RouteHelp.Unblock)
    trust == Trust.ReplacementRequired ->
        SendGate(false, "This contact's identity needs review before you can send.", RouteHelp.ReviewTrust)
    trust != Trust.Verified -> SendGate(false, "This contact is not verified. Pair again to send.", RouteHelp.ReviewTrust)
    route == Route.Active -> SendGate(true, null)
    route == Route.Pending -> SendGate(false, "The link to this contact is not finished yet.", RouteHelp.FixLink)
    route == Route.Unavailable -> SendGate(
        true, "The link to this contact is broken. Messages wait until it is fixed.", RouteHelp.FixLink, live = false,
    )
    else -> SendGate(false, "There is no link to this contact.", RouteHelp.FixLink)
}

fun canSend(gate: SendGate, text: String, inFlight: Boolean) = gate.allowed && !inFlight && text.isNotBlank()

fun routeContext(trust: Trust, route: Route): String? = when {
    trust == Trust.Revoked -> "Trust revoked"
    trust == Trust.ReplacementRequired -> "Identity review needed"
    route == Route.Active -> null
    route == Route.Pending -> "Link pending"
    route == Route.CleanupPending -> "Cleanup pending"
    route == Route.Unavailable -> "Link broken"
    else -> "Disconnected"
}

/** The page where what stops a chat can be solved. */
fun solve(help: RouteHelp, contact: ContactId): Screen = when (help) {
    RouteHelp.FixLink -> Screen.FixLink(contact)
    RouteHelp.ReviewTrust -> Screen.ChatConnection(contact)
    RouteHelp.Unblock, RouteHelp.None -> Screen.Contact(contact)
}

fun trustText(trust: Trust) = when (trust) {
    Trust.Unverified -> "Not verified"
    Trust.Verified -> "Verified by you"
    Trust.ReplacementRequired -> "Identity change needs review"
    Trust.Revoked -> "Revoked"
}

/** A new pairing is needed without trust, and unblocking comes first. */
fun canFixLink(contact: ContactView) = contact.trust == Trust.Verified && !contact.blocked

fun routeDescription(route: Route) = when (route) {
    Route.Missing -> "No link"
    Route.Pending -> "Link pending, not confirmed"
    Route.Active -> "Linked"
    Route.Disconnected -> "Disconnected"
    Route.CleanupPending -> "Disconnected locally. Server cleanup pending; remote state unknown"
    Route.Revoked -> "Link revoked"
    Route.Unavailable -> "Link broken: the server no longer lists it"
}

fun fixResultText(result: LinkFixResult, name: String) = when (result) {
    LinkFixResult.Fixed -> "Link fixed"
    LinkFixResult.WrongCode -> "The server does not know this code. Check it, or ask $name for a new one."
    LinkFixResult.CodeUsedUp -> "This code ran out or was already used. Ask $name for a new one."
    LinkFixResult.OwnCode -> "This is your own code. $name has to enter it, on their phone."
    LinkFixResult.CodeExpired -> "The code ran out before it was used. Get a new one."
    LinkFixResult.UsedByOther ->
        "The code was used by somebody else, not by $name. Their link was removed and nothing was sent to them. Get a new code."
    LinkFixResult.NoAnswer ->
        "$name's app did not confirm the link. The code may come from someone else, or ARQS Chat was closed there. Try " +
            "again with a new code. If $name lost their identity, you have to pair again with New contact."
    LinkFixResult.NoServer -> "The server could not be reached. Try again."
}

fun errorText(error: ChatError): String = when (error.code) {
    ErrorCode.SetupRequired -> "Finish setup first."
    ErrorCode.KeyUnavailable ->
        if (error.nextAction == NextAction.Review) "A saved pairing's key is lost. See the notice on the chat list."
        else "Your identity key is temporarily unavailable. Try again."
    ErrorCode.IdentityLost -> "Your identity was permanently lost. Only an explicit reset can continue."
    ErrorCode.Invalid -> "That is not valid here."
    ErrorCode.ClockChanged -> "The phone's clock went backwards. Check the date and time, then try again."
    ErrorCode.Oversize -> "That is too large."
    ErrorCode.Unsupported -> "Not supported by this version."
    ErrorCode.Expired -> "This pairing expired. Start a new one."
    ErrorCode.Cancelled -> "This pairing was cancelled."
    ErrorCode.PairingMismatch -> "This pairing data does not match the current pairing."
    ErrorCode.VerificationRequired -> "Approve the pairing first."
    ErrorCode.ReplacementRequired -> "This person is already a contact. Confirm identity continuity to continue."
    ErrorCode.WrongOrigin -> "This pairing uses a different server."
    ErrorCode.NicknameConflict -> "Another contact already has that nickname."
    ErrorCode.Blocked -> "This contact is blocked."
    ErrorCode.RouteUnavailable -> "No link is available right now."
    ErrorCode.CleanupPending -> "Server cleanup is still pending."
    ErrorCode.Temporary -> "Temporary problem. Try again."
    ErrorCode.RateLimited -> "The server is busy. Try again later."
    ErrorCode.Uncertain -> "The outcome is unknown. It may or may not have succeeded."
    ErrorCode.TerminalSend -> "The message was rejected and could not be sent."
    ErrorCode.StorageUnavailable -> "Local storage is unavailable."
    ErrorCode.Unexpected -> "Something unexpected went wrong. Details you can copy:\n${error.details}"
    ErrorCode.Permission -> "A permission is needed."
}

/** Returns the normalized HTTPS origin, or null when the input is not a bare HTTPS origin. */
fun httpsOrigin(input: String): String? {
    val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    if (uri.path.orEmpty() !in setOf("", "/")) return null
    return "https://" + host.lowercase(Locale.ROOT) + if (uri.port == -1) "" else ":${uri.port}"
}

const val MAX_NAME_BYTES = 256

fun nameProblem(name: String): String? = when {
    name.isBlank() -> "A display name is required."
    name.trim().toByteArray().size > MAX_NAME_BYTES -> "That name is too long."
    else -> null
}

fun initials(name: String): String = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2)
    .joinToString("") { String(Character.toChars(it.codePointAt(0))) }.uppercase().ifEmpty { "?" }

fun timeLabel(instant: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = instant.atZone(zone)
    val formatter = if (at.toLocalDate() == now.atZone(zone).toLocalDate()) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    } else {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    }
    return formatter.format(at)
}

/** A date separator goes above [current] when it starts a new calendar day. */
fun startsDay(older: Instant?, current: Instant, zone: ZoneId = ZoneId.systemDefault()) =
    older == null || older.atZone(zone).toLocalDate() != current.atZone(zone).toLocalDate()

fun preview(summary: ConversationSummary): String = summary.draft?.text?.takeIf { it.isNotBlank() }
    ?.let { "Draft: $it" } ?: summary.preview ?: "No messages yet"

/** Recent activity first; ties broken by ID so the order is stable. */
fun ordered(conversations: List<ConversationSummary>) =
    conversations.sortedWith(compareByDescending<ConversationSummary> { it.updatedAt }.thenBy { it.id.value })
