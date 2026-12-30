package us.voidpoint.arqs.chat.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

@Composable
fun NewChatScreen(model: AppViewModel) {
    val input = rememberPairingInput(model)
    var advanced by remember { mutableStateOf(false) }
    Page("New contact", model::back) { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ConnectionNotice(model)
            Text("Pair with someone to start a chat. One person shows an invitation and the other scans it.")
            WideButton("Show invitation", enabled = !model.startingPairing) { model.startPairing(PairingMode.Combined) }
            if (model.startingPairing) LinearProgressIndicator(Modifier.fillMaxWidth())
            WideButton("Scan invitation", onClick = input.scan)
            WideOutlinedButton("Paste pairing data", onClick = input.paste)
            WideOutlinedButton("Import pairing file", onClick = input.file)
            // The engine also reports pairings that outlived the process.
            val stored by model.engine.pendingPairings.collectAsStateWithLifecycle()
            (stored + model.openPairings).distinct().asReversed().forEach { id ->
                key(id) { ResumeButton(model, id, listed = id in stored) }
            }
            TextButton(onClick = { advanced = !advanced }) { Label(if (advanced) "Hide advanced" else "Advanced") }
            if (advanced) {
                WideOutlinedButton("Identity-only invitation") { model.startPairing(PairingMode.IdentityOnly) }
                Note("Verifies identity without creating a link. Messages cannot be sent until a link exists.")
            }
        }
    }
}

@Composable
private fun ResumeButton(model: AppViewModel, id: SessionId, listed: Boolean) {
    val load by remember(id) { model.engine.pairing(id) }.collectAsStateWithLifecycle(Load.Loading)
    val view = (load as? Load.Data)?.value ?: return
    // A response is over once the engine no longer waits for its answer, also when the two paired otherwise.
    if (!listed && panel(view, reviewDismissed = false, responseClosed = false) == PairingPanel.ResponseQr) return
    val label = resumeLabel(view) ?: return
    WideOutlinedButton(label) { model.resumePairing(id) }
    if (view.awaitingPeer) Note(unfinishedText(view))
}

/** Says what an answered invitation still waits for. */
fun unfinishedText(view: PairingView): String =
    (shownName(view.displayHint) ?: "The other person") +
        " has not scanned and approved your response yet. Until then this pairing is not finished."

fun resumeLabel(view: PairingView): String? {
    val who = shownName(view.displayHint)?.let { " ($it)" }.orEmpty()
    return when (panel(view, reviewDismissed = false, responseClosed = false)) {
        PairingPanel.Invitation -> "Resume invitation"
        PairingPanel.Review -> "Resume review$who"
        PairingPanel.ResponseQr -> "Show pairing response again$who"
        PairingPanel.Outcome -> "Pairing status$who"
        PairingPanel.Ended -> null
    }
}

@Composable
fun PairingScreen(model: AppViewModel, session: SessionId) {
    val load by remember(session) { model.engine.pairing(session) }.collectAsStateWithLifecycle(Load.Loading)
    val state = model.pairingState(session)
    val input = rememberPairingInput(model)
    Page("Pairing", { model.closePairing(session) }) { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val current = load) {
                Load.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is Load.Failed -> {
                    Text(errorText(current.error))
                    WideButton("Back") { model.finishPairing(session) }
                }
                is Load.Data -> PairingContent(model, current.value, state, input)
            }
        }
    }
}

@Composable
private fun PairingContent(model: AppViewModel, view: PairingView, state: PairingUiState, input: PairingInput) {
    view.error?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
    when (panel(view, state.dismissedReview == view.review && view.review != null, state.responseClosed)) {
        PairingPanel.Invitation -> {
            Heading("Step 1 of 2 · Invitation")
            Artifact(model, view, state, response = false) {
                Text("Let the other person scan this code, then scan their response.")
                view.expiresAt?.let { Expiry(it) }
            }
            WideButton("Scan response", onClick = input.scan)
            WideOutlinedButton("Paste response", onClick = input.paste)
            WideOutlinedButton("Import response file", onClick = input.file)
            WideOutlinedButton("Close (keep invitation)") { model.closePairing(view.id) }
            TextButton(onClick = { model.cancelPairing(view.id) }) { Label("Cancel pairing") }
        }
        PairingPanel.Review -> {
            val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
            val incomplete = diagnostics.incompletePairings.firstOrNull { it.fingerprint == view.fingerprint }
            PairingReview(
                view, state.busy,
                onApprove = { model.approve(view, replaceIncomplete = incomplete?.id) },
                onDecline = {
                    if (view.role == PairingRole.Responder) {
                        model.submit(Command.DeclinePairing(view.id)) { model.finishPairing(view.id) }
                    } else {
                        model.dismissReview(view)
                    }
                },
                replacesIncomplete = incomplete != null,
            )
        }
        PairingPanel.ResponseQr -> {
            Heading("Step 2 of 2 · Response")
            Artifact(model, view, state, response = true) {
                Text("Show this response to the person who invited you. They must scan and approve it.")
                if (view.awaitingPeer) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Waiting for the other device. This closes when it answers; you can also leave.")
                }
            }
            WideButton(if (view.awaitingPeer) "Close (finishes in the background)" else "Done") {
                state.responseClosed = true
            }
        }
        PairingPanel.Outcome -> {
            RouteStatus(
                routeOptions(view),
                onRetry = { model.retryRoute(view.id) },
                onKeep = { model.submit(Command.KeepIdentityOnly(view.id)) },
                onDiscard = { model.submit(Command.DiscardPending(view.id)) { model.finishPairing(view.id) } },
                onRemove = {
                    model.viewModelScope.launch {
                        val contact = model.contactsWith(view.fingerprint).singleOrNull()
                        if (contact == null) model.message = "Open the contact from the chat list to remove it."
                        else model.navigate(Screen.Contact(contact.id))
                    }
                },
            )
            if (view.role == PairingRole.Responder && view.stage == PairingStage.Paired) {
                WideOutlinedButton("Show response QR again") {
                    state.responseClosed = false
                    model.export(view.id)
                }
            }
            WideButton("Done") { model.finishPairing(view.id) }
        }
        PairingPanel.Ended -> {
            Text(if (view.stage == PairingStage.Expired) "This pairing expired." else "This pairing was cancelled.")
            WideButton("Back") { model.finishPairing(view.id) }
        }
    }
    state.replacement?.let { candidates ->
        ReplacementDialog(
            candidates.singleOrNull(), view.fingerprint.orEmpty(),
            onConfirm = { model.approve(view, it) },
            onDismiss = { state.replacement = null },
        )
    }
}

@Composable
private fun Expiry(at: Instant) {
    Note("Expires at " + timeLabel(at, Instant.now(), ZoneId.systemDefault()) + " (ten minutes after creation).")
}

/** The QR, then what to do with it in [below], then copy and file export of the identical bytes. */
@Composable
private fun Artifact(
    model: AppViewModel, view: PairingView, state: PairingUiState, response: Boolean, below: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(view.id, response) { if (state.exported == null) model.export(view.id) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val bytes = state.exported?.copyBytes()
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) } }
            }
            model.message = if (written.isSuccess) "Pairing file saved." else "The file could not be saved."
        }
    }
    val exported = state.exported
    val problem = state.exportError
    when {
        exported != null -> {
            val text = remember(exported) { exported.copyBytes().toString(Charsets.UTF_8) }
            PairingCode(text, if (response) "Response QR code" else "Invitation QR code")
            below()
            Note("This is short-lived private routing data. Share it only with the intended person.")
            WideOutlinedButton("Copy pairing data") { copyText(context, "ARQS Chat pairing", text, sensitive = true) }
            WideOutlinedButton("Save as file") { save.launch("arqs-chat-pairing.txt") }
        }
        problem != null -> {
            Text(errorText(problem), color = MaterialTheme.colorScheme.error)
            WideOutlinedButton("Try again") { model.export(view.id) }
            if (problem.code == ErrorCode.RouteUnavailable && view.mode == PairingMode.Combined && !response) {
                WideOutlinedButton("Use an identity-only invitation") {
                    model.finishPairing(view.id)
                    model.startPairing(PairingMode.IdentityOnly)
                }
            }
        }
        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

private const val CODE_MS = 800L

/** The codes of [text], one after the other, as large and as bright as the screen allows. */
@Composable
private fun PairingCode(text: String, description: String) {
    // Versions before 0.27.0 read only the single, finer code.
    var single by rememberSaveable { mutableStateOf(false) }
    // Encoded off the main thread. Null means encoding is still running.
    val images by produceState<List<ImageBitmap?>?>(null, text, single) {
        value = null
        value = withContext(Dispatchers.Default) {
            val codes = if (single) null else pairingCodes(text)
            if (codes == null) listOf(pairingQr(text)?.asImageBitmap())
            else pairingImages(codes).map { it?.asImageBitmap() }
        }
    }
    val shown = images
    if (shown == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    if (null in shown) {
        Text("This data does not fit in a QR code. Use copy or a file.")
        return
    }
    BrightScreen()
    val current by produceState(0, shown) {
        while (shown.size > 1) {
            delay(CODE_MS)
            value = (value + 1) % shown.size
        }
    }
    // As wide as the page, but whole on screen below the title and heading, also on a tablet on its side.
    val side = (LocalConfiguration.current.screenHeightDp - 160).coerceAtLeast(240).dp
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Image(
            shown[current % shown.size]!!, description,
            Modifier.widthIn(max = side).fillMaxWidth().aspectRatio(1f).background(Color.White).testTag("pairing-qr"),
        )
    }
    if (shown.size > 1) Note("The code changes by itself. The other person holds the camera on it until all are read.")
    TextButton(onClick = { single = !single }) {
        Label(if (single) "Show the normal codes" else "Their app is older: show one code")
    }
}

/** Full brightness and no sleep while a code is on screen, for this window only. */
@Composable
private fun BrightScreen() {
    val view = LocalView.current
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        fun brightness(value: Float) = window?.let { it.attributes = it.attributes.apply { screenBrightness = value } }
        brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL)
        view.keepScreenOn = true
        onDispose {
            brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            view.keepScreenOn = false
        }
    }
}

/** Always shows the full fingerprint. Nothing approves by itself; the warning adds no step. */
@Composable
fun PairingReview(
    view: PairingView,
    busy: Boolean,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    replacesIncomplete: Boolean = false,
) {
    val context = LocalContext.current
    val fingerprint = view.fingerprint
    var explain by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading("Review before approving")
        shownName(view.displayHint)?.let { Text("Name (not verified): $it") }
        Text("First received: " + sourceDescription(view.source))
        Text("Full identity fingerprint")
        Column {
            Text(
                fingerprint ?: "Unavailable",
                Modifier.testTag("fingerprint").semantics {
                    contentDescription = "Fingerprint " + (fingerprint ?: "unavailable")
                },
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (fingerprint != null) {
            TextButton(onClick = { copyText(context, "Fingerprint", fingerprint) }) { Label("Copy fingerprint") }
        }
        if (replacesIncomplete) {
            Text(
                "You approved this fingerprint before, but that pairing was not completed. " +
                    "Trusting it now replaces that one.",
            )
        }
        Row(
            Modifier.fillMaxWidth().testTag("trust-warning")
                .clickable(onClickLabel = "Explain", role = Role.Button) { explain = true }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(8.dp))
            Text(TRUST_WARNING, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        WideButton("I trust this fingerprint", enabled = !busy && canApprove(view), onClick = onApprove)
        WideOutlinedButton("Cancel", onClick = onDecline)
    }
    if (explain) {
        AlertDialog(
            onDismissRequest = { explain = false },
            title = { Text("About this fingerprint") },
            text = { Text(TRUST_EXPLANATION, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { explain = false }) { Label("Close") } },
        )
    }
}

@Composable
fun RouteStatus(
    options: RouteOptions,
    onRetry: () -> Unit,
    onKeep: () -> Unit,
    onDiscard: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading(options.headline)
        Text(options.detail)
        if (options.retry) WideButton("Retry link", onClick = onRetry)
        if (options.keepIdentityOnly) WideOutlinedButton("Keep contact without link", onClick = onKeep)
        if (options.discard) WideOutlinedButton("Discard pending pairing") { confirm = true }
        if (options.removeContact) WideOutlinedButton("Remove contact", onClick = onRemove)
    }
    if (confirm) {
        Confirm(
            "Discard pending pairing?", "The approved identity is forgotten on this device.", "Discard",
            onDiscard, { confirm = false },
        )
    }
}

/** Identity continuity is offered only for the contact that already holds this exact fingerprint. */
@Composable
fun ReplacementDialog(
    target: ContactView?,
    newFingerprint: String,
    onConfirm: (ContactId) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Replace an earlier pairing?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (target == null) {
                    Text(
                        "The app cannot tell which contact this would replace, so it will not guess. Your existing " +
                            "trust is unchanged.",
                    )
                } else {
                    val name = target.nickname ?: target.peerName ?: "this contact"
                    Text(
                        "This is a decision that the new pairing continues the identity of $name. The earlier " +
                            "pairing with $name is replaced and the chat is kept.",
                    )
                    Text("Earlier fingerprint: " + target.fingerprint.orEmpty())
                    Text("New fingerprint: $newFingerprint")
                }
            }
        },
        confirmButton = {
            if (target != null) TextButton(onClick = { onConfirm(target.id) }) { Label("Replace pairing") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Label("Keep existing") } },
    )
}
