package us.voidpoint.arqs.chat.ui.logic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.*

/** Direct-device confirmation is offered only for a camera scan. */
fun methods(source: PairingSource?): List<Verification> = buildList {
    if (source == PairingSource.Camera) add(Verification.InPerson)
    add(Verification.TrustedChannel)
    add(Verification.IndependentFingerprint)
}

fun methodTitle(method: Verification) = when (method) {
    Verification.InPerson -> "Direct device"
    Verification.TrustedChannel -> "Trusted external channel"
    Verification.IndependentFingerprint -> "Independent fingerprint comparison"
}

fun methodDescription(method: Verification) = when (method) {
    Verification.InPerson ->
        "I scanned this from the intended person's screen and their device is with me. The app does not check " +
            "proximity. A screenshot or forwarded photo does not count."
    Verification.TrustedChannel -> "I trust the channel this arrived through. The app does not check the channel."
    Verification.IndependentFingerprint ->
        "I compared the full fingerprint using a separate source, not a value sent along with this data."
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

/** Nothing approves by itself. The engine, not the UI, judges whether a typed fingerprint matches. */
fun canApprove(view: PairingView, method: Verification?, typed: String): Boolean =
    awaitingApproval(view) && view.review != null && view.fingerprint != null &&
        method != null && method in methods(view.source) &&
        (method != Verification.IndependentFingerprint || typed.isNotBlank())

enum class PairingPanel { Invitation, Review, ResponseQr, Outcome, Ended }

fun panel(view: PairingView, reviewDismissed: Boolean, responseClosed: Boolean): PairingPanel = when {
    view.stage == PairingStage.Expired || view.stage == PairingStage.Cancelled -> PairingPanel.Ended
    view.stage == PairingStage.Paired ->
        if (view.role == PairingRole.Responder && !responseClosed) PairingPanel.ResponseQr else PairingPanel.Outcome
    view.role == PairingRole.Responder -> PairingPanel.Review
    view.stage == PairingStage.Response && !reviewDismissed -> PairingPanel.Review
    else -> PairingPanel.Invitation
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
    val headline = when {
        linked -> "Identity approved and linked"
        pending -> "Identity approved, link not confirmed"
        else -> "Identity approved, no link"
    }
    val remote = if (view.remoteCompletionKnown) "" else " This device cannot confirm that the other device finished."
    val detail = (if (linked) "Messages can be sent." else "Messages cannot be sent until a link is confirmed.") + remote
    return RouteOptions(
        headline, detail,
        retry = pending,
        keepIdentityOnly = pending,
        discard = identityOnly && !linked,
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
    method: Verification,
    typed: String,
    replace: ContactId?,
    onResponse: (Admission<PairingBytes>) -> Unit,
    onRouteResult: (Admission<OperationId>) -> Unit,
): Admission<OperationId> {
    val review = view.review ?: return Admission.Rejected(ChatError(ErrorCode.PairingMismatch, false, NextAction.None))
    val matched = typed.takeIf { method == Verification.IndependentFingerprint }
    val result = engine.submit(Command.ApprovePairing(view.id, review, method, matched, replace))
    if (result !is Admission.Accepted) return result
    if (view.role == PairingRole.Responder) onResponse(engine.exportPairing(view.id))
    if (view.mode != PairingMode.IdentityOnly) {
        routeScope.launch { onRouteResult(engine.submit(Command.RetryPairingRoute(view.id))) }
    }
    return result
}
