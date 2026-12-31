package us.voidpoint.arqs.chat.ui.logic

import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.*

const val TRUST_WARNING = "ARQS Chat can't confirm who this fingerprint belongs to."

const val TRUST_EXPLANATION =
    "Encryption protects your messages for whoever holds the key with this fingerprint. ARQS Chat cannot " +
        "tell who that person is. You decide, based on where the code came from. If you like, you can also " +
        "compare this fingerprint with the one the other person sees as their own in Settings."

private const val SHOWN_NAME_CODE_POINTS = 64

/** The unverified name from an artifact, made safe to show on one line; null when there is none. */
fun shownName(hint: String?): String? {
    if (hint == null) return null
    val hidden = setOf(
        Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt(),
    )
    val kept = StringBuilder()
    hint.codePoints().filter { Character.getType(it) !in hidden }.limit(SHOWN_NAME_CODE_POINTS.toLong())
        .forEach { kept.appendCodePoint(it) }
    return kept.toString().trim().ifEmpty { null }
}

fun sourceDescription(source: PairingSource?) = when (source) {
    PairingSource.Camera -> "Scanned with the camera"
    PairingSource.Paste -> "Pasted as text"
    PairingSource.File -> "Imported from a file"
    null -> "Unknown"
}

/**
 * Stages as the pairing coordinator reports them: the responder approves in Review; the inviter approves in
 * Response, once it has imported the response. Approval by either side gives Paired.
 */
fun awaitingApproval(view: PairingView) = when (view.role) {
    PairingRole.Responder -> view.stage == PairingStage.Review
    PairingRole.Initiator -> view.stage == PairingStage.Response
}

/** Still waiting on the inviter's side. An identity-only invitation is in the IdentityOnly stage. */
fun outstandingInvitation(view: PairingView) = view.role == PairingRole.Initiator &&
    view.stage in setOf(PairingStage.Invitation, PairingStage.IdentityOnly, PairingStage.Response)

/** Nothing approves by itself; this only says whether the user's confirmation can be given. */
fun canApprove(view: PairingView): Boolean =
    awaitingApproval(view) && view.review != null && view.fingerprint != null

enum class PairingPanel { Invitation, Review, ResponseQr, Outcome, Ended }

fun panel(view: PairingView, reviewDismissed: Boolean, responseClosed: Boolean): PairingPanel = when {
    view.stage == PairingStage.Expired || view.stage == PairingStage.Cancelled -> PairingPanel.Ended
    view.stage == PairingStage.Paired ->
        if (view.role == PairingRole.Responder && !responseClosed && !view.peerConfirmed) {
            PairingPanel.ResponseQr
        } else {
            PairingPanel.Outcome
        }
    view.role == PairingRole.Responder -> PairingPanel.Review
    view.stage == PairingStage.Response && !reviewDismissed -> PairingPanel.Review
    else -> PairingPanel.Invitation
}

/** Whether the time for the exchange has run out before it was complete. Nothing expires after that. */
fun ranOut(view: PairingView, now: Instant): Boolean {
    if (view.stage == PairingStage.Expired) return true
    val end = view.expiresAt ?: return false
    val open = view.stage == PairingStage.Paired && view.role == PairingRole.Responder && view.awaitingPeer ||
        view.role == PairingRole.Initiator && view.stage in setOf(PairingStage.Invitation, PairingStage.IdentityOnly) ||
        view.role == PairingRole.Responder && view.stage == PairingStage.Review
    return open && now >= end
}

/**
 * How long is left, in words. The time runs from the moment the invitation was made, which only the inviting
 * phone knows; the other one can only say when it will certainly be over.
 */
fun timeLeft(view: PairingView, now: Instant): String? {
    val seconds = Duration.between(now, view.expiresAt ?: return null).seconds
    if (seconds <= 0) return null
    val left = if (seconds < 60) "less than a minute left" else "${(seconds + 59) / 60} min left"
    return if (view.role == PairingRole.Responder && seconds >= 60) "at most $left" else left
}

/** An unfinished pairing on the chat list. [over] when its time ran out. */
data class PairingEntry(val title: String, val text: String, val over: Boolean)

/** What the chat list says about [view], or null when there is nothing left to do for it. */
fun pairingEntry(view: PairingView, now: Instant): PairingEntry? {
    val name = shownName(view.displayHint)
    val title = if (name != null) "Pairing with $name" else "Pairing"
    if (view.peerConfirmed || view.stage == PairingStage.Cancelled) return null
    if (ranOut(view, now)) return PairingEntry(title, "The time ran out. Tap to start again.", over = true)
    val left = timeLeft(view, now)?.let { " " + it.replaceFirstChar(Char::uppercase) + "." }.orEmpty()
    val text = when {
        awaitingApproval(view) -> "Tap to review and approve it.$left"
        outstandingInvitation(view) ->
            "Not finished. The other person scans your invitation, then you scan their response.$left"
        !view.awaitingPeer -> return null
        view.role == PairingRole.Responder ->
            "Open ARQS Chat on their phone to finish: scan your response there and approve it.$left"
        else -> "Open ARQS Chat on their phone to finish."
    }
    return PairingEntry(title, text, over = false)
}

data class RouteOptions(
    val headline: String,
    val detail: String,
    val retry: Boolean,
    val keepIdentityOnly: Boolean,
    val discard: Boolean,
    val removeContact: Boolean,
)

/**
 * For a paired session. The view does not say whether a route attempt has started, and UI memory can be lost, so
 * discard is offered only for identity-only pairings, which never attempt a route.
 */
fun routeOptions(view: PairingView): RouteOptions {
    val linked = view.route == Route.Active
    val identityOnly = view.mode == PairingMode.IdentityOnly
    val pending = !identityOnly && view.route == Route.Pending
    val waiting = linked && view.awaitingPeer
    val headline = when {
        view.peerConfirmed -> "Pairing successful"
        waiting -> "Waiting for the other phone"
        linked -> "Identity approved and linked"
        pending -> "Identity approved, link not confirmed"
        else -> "Identity approved, no link"
    }
    val remote = if (view.remoteCompletionKnown) "" else " This device cannot confirm that the other device finished."
    val detail = if (waiting) {
        "You have approved. Now open ARQS Chat on the other phone. Keep it open on both phones until they say " +
            "Pairing successful."
    } else {
        (if (linked) "Messages can be sent." else "Messages cannot be sent until a link is confirmed.") + remote
    }
    return RouteOptions(
        headline, detail,
        retry = pending,
        keepIdentityOnly = pending,
        discard = identityOnly && !linked && !view.published,
        removeContact = !linked,
    )
}

/**
 * Approves, then for a responder exports the response before and independently of any route work, so a slow or
 * failing route never delays the response QR.
 */
suspend fun approveAndContinue(
    engine: ChatEngine,
    routeScope: CoroutineScope,
    view: PairingView,
    replace: ContactId?,
    onResponse: (Admission<PairingBytes>) -> Unit,
    onRouteResult: (Admission<OperationId>) -> Unit,
    replaceIncomplete: String? = null,
): Admission<OperationId> {
    val review = view.review ?: return Admission.Rejected(ChatError(ErrorCode.PairingMismatch, false, NextAction.None))
    val result = engine.submit(Command.ApprovePairing(view.id, review, replace, replaceIncomplete))
    if (result !is Admission.Accepted) return result
    if (view.role == PairingRole.Responder) onResponse(engine.exportPairing(view.id))
    if (view.mode != PairingMode.IdentityOnly) {
        routeScope.launch { onRouteResult(engine.submit(Command.RetryPairingRoute(view.id))) }
    }
    return result
}
