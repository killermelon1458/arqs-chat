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

/** Nothing approves by itself. The engine, not the UI, judges whether a typed fingerprint matches. */
fun canApprove(view: PairingView, method: Verification?, typed: String): Boolean =
    view.stage == PairingStage.Review && view.review != null && view.fingerprint != null &&
        method != null && method in methods(view.source) &&
        (method != Verification.IndependentFingerprint || typed.isNotBlank())

enum class PairingPanel { Invitation, Review, ResponseQr, Outcome, Ended }

fun panel(view: PairingView, reviewDismissed: Boolean, responseClosed: Boolean): PairingPanel = when (view.stage) {
    PairingStage.Invitation -> PairingPanel.Invitation
    PairingStage.Review ->
        if (view.role == PairingRole.Initiator && reviewDismissed) PairingPanel.Invitation else PairingPanel.Review
    PairingStage.Response ->
        if (view.role == PairingRole.Responder && !responseClosed) PairingPanel.ResponseQr else PairingPanel.Outcome
    PairingStage.IdentityOnly, PairingStage.Paired -> PairingPanel.Outcome
    PairingStage.Expired, PairingStage.Cancelled -> PairingPanel.Ended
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
 * Discard is offered only while no route attempt has started. [attempted] is what this UI knows; any route state
 * other than Missing also proves an attempt.
 */
fun routeOptions(view: PairingView, attempted: Boolean): RouteOptions {
    val started = attempted || view.route != Route.Missing
    val linked = view.route == Route.Active
    val identityOnly = view.stage == PairingStage.IdentityOnly || view.mode == PairingMode.IdentityOnly
    val headline = when {
        linked -> "Identity approved and linked"
        identityOnly -> "Identity approved, no link"
        view.route == Route.Missing && !started -> "Identity approved, not linked"
        else -> "Identity approved, link not confirmed"
    }
    val remote = if (view.remoteCompletionKnown) "" else " This device cannot confirm that the other device finished."
    val detail = (if (linked) "Messages can be sent." else "Messages cannot be sent until a link is confirmed.") + remote
    return RouteOptions(
        headline, detail,
        retry = !linked && !identityOnly,
        keepIdentityOnly = !linked && !identityOnly,
        discard = !linked && !identityOnly && !started,
        removeContact = !linked && started && !identityOnly,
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
    onRouteAttempt: () -> Unit,
    onRouteResult: (Admission<OperationId>) -> Unit,
): Admission<OperationId> {
    val review = view.review ?: return Admission.Rejected(ChatError(ErrorCode.PairingMismatch, false, NextAction.None))
    val matched = typed.takeIf { method == Verification.IndependentFingerprint }
    val result = engine.submit(Command.ApprovePairing(view.id, review, method, matched, replace))
    if (result !is Admission.Accepted) return result
    if (view.role == PairingRole.Responder) onResponse(engine.exportPairing(view.id))
    if (view.mode != PairingMode.IdentityOnly) {
        onRouteAttempt()
        routeScope.launch { onRouteResult(engine.submit(Command.RetryPairingRoute(view.id))) }
    }
    return result
}
