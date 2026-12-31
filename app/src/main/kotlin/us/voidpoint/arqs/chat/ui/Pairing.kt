package us.voidpoint.arqs.chat.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PersonAdd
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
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
    if (ranOut(view, rememberNow().value)) return
    // A response is over once the engine no longer waits for its answer, also when the two paired otherwise.
    if (!listed && panel(view, reviewDismissed = false, responseClosed = false) == PairingPanel.ResponseQr) return
    val label = resumeLabel(view) ?: return
    WideOutlinedButton(label) { model.resumePairing(id) }
    if (view.awaitingPeer) Note(unfinishedText(view))
}

/** Says what an answered invitation still waits for. */
fun unfinishedText(view: PairingView): String =
    "Not finished until " + (shownName(view.displayHint) ?: "the other person") +
        " scans your response and approves it. Keep ARQS Chat open on both phones."

/** The time, for what is shown about a limit. */
@Composable
internal fun rememberNow(): State<Instant> = produceState(Instant.now()) {
    while (true) {
        // On the second, so that a countdown changes evenly and alike on two phones.
        delay(1_000 - Instant.now().toEpochMilli().mod(1_000L))
        value = Instant.now()
    }
}

/** Unfinished pairings on the chat list, so that closing one does not hide what it waits for. */
@Composable
fun PairingEntries(model: AppViewModel) {
    val stored by model.engine.pendingPairings.collectAsStateWithLifecycle()
    (stored + model.openPairings).distinct().forEach { id -> key(id) { EntryRow(model, id) } }
}

@Composable
private fun EntryRow(model: AppViewModel, id: SessionId) {
    val load by remember(id) { model.engine.pairing(id) }.collectAsStateWithLifecycle(Load.Loading)
    val view = (load as? Load.Data)?.value ?: return
    val now by rememberNow()
    PairingEntryRow(pairingEntry(view, now) ?: return, onOpen = { model.resumePairing(id) }, onDismiss = { model.drop(id) })
}

@Composable
fun PairingEntryRow(entry: PairingEntry, onOpen: () -> Unit, onDismiss: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Open pairing", onClick = onOpen).testTag("pairing-entry"),
        leadingContent = { Icon(Icons.Default.PersonAdd, null, Modifier.size(40.dp)) },
        headlineContent = { Timed(entry.countdown) { Text(entry.title, it, fontWeight = FontWeight.Bold) } },
        supportingContent = { Text(entry.text) },
        trailingContent = if (!entry.over) null else {
            { IconButton(onClick = onDismiss, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Dismiss") } }
        },
    )
}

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
    val now by rememberNow()
    val over = ranOut(view, now)
    // That the time ran out is said below, with what to do about it.
    view.error?.takeUnless { over }?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
    when (panel(view, state.dismissedReview == view.review && view.review != null, state.responseClosed)) {
        PairingPanel.Invitation -> if (over) RanOut(model, view) else {
            TimedHeading("Step 1 of 2 · Invitation", countdown(view, now))
            Artifact(model, view, state, response = false) {
                Text(
                    "The other person taps Scan invitation and scans this code. Their phone then shows a response: " +
                        "tap Scan response here and scan it.",
                )
                TimeLimit(view, now)
            }
            WideButton("Scan response", onClick = input.scan)
            WideOutlinedButton("Paste response", onClick = input.paste)
            WideOutlinedButton("Import response file", onClick = input.file)
            WideOutlinedButton("Close (keep invitation)") { model.closePairing(view.id) }
            TextButton(onClick = { model.cancelPairing(view.id) }) { Label("Cancel pairing") }
        }
        PairingPanel.Review -> if (over) RanOut(model, view) else {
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
                countdown = countdown(view, now), probablyOver = probablyOver(view, now),
            )
        }
        PairingPanel.ResponseQr -> if (over) RanOut(model, view) else {
            TimedHeading("Step 2 of 2 · Response", countdown(view, now))
            Artifact(model, view, state, response = true) {
                Text(
                    "Now use the other phone: tap Scan response, scan this code and approve." +
                        if (view.awaitingPeer) " Keep ARQS Chat open on both phones until they say Pairing successful." else "",
                )
                if (view.awaitingPeer) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TimeLimit(view, now)
                }
            }
            WideButton(if (view.awaitingPeer) "Close (not finished yet)" else "Done") {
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
        PairingPanel.Ended -> if (over) RanOut(model, view) else {
            Text("This pairing was cancelled.")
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
private fun TimeLimit(view: PairingView, now: Instant) {
    val end = view.expiresAt ?: return
    if (probablyOver(view, now)) return Note(PROBABLY_OVER)
    val known = if (view.role == PairingRole.Initiator) end else view.statedEnd
    Note(
        (if (known == null) "The other phone shows the exact time."
        else "Both scans must be done by " + timeLabel(known, now, ZoneId.systemDefault()) + ".") + " Once pairing is complete, nothing expires.",
    )
}

@Composable
private fun RanOut(model: AppViewModel, view: PairingView) {
    Heading("The time ran out")
    val answered = view.role == PairingRole.Responder && view.stage == PairingStage.Paired
    Text(
        if (answered) {
            "The other phone has not answered. If this pairing was approved there in time, it still finishes by " +
                "itself. Otherwise start again on both phones."
        } else "This pairing was not completed within ten minutes. Start again on both phones.",
    )
    WideButton(if (view.role == PairingRole.Initiator) "Show a new invitation" else "Scan a new invitation") {
        model.startAgain(view)
    }
    WideOutlinedButton("Close") { model.finishPairing(view.id) }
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

/** [text] as one code, or on request as a series of smaller ones, as large and as bright as the screen allows. */
@Composable
private fun PairingCode(text: String, description: String) {
    // For cameras that cannot take the fine single code.
    var series by rememberSaveable { mutableStateOf(false) }
    // Encoded off the main thread. Null means encoding is still running.
    val images by produceState<List<ImageBitmap?>?>(null, text, series) {
        value = null
        value = withContext(Dispatchers.Default) {
            if (series) pairingImages(pairingCodes(text).orEmpty()).map { it?.asImageBitmap() }
            else listOf(pairingCode(text)?.let(::singlePairingImage)?.asImageBitmap())
        }
    }
    val shown = images
    if (shown == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    if (shown.isEmpty() || null in shown) {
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
    WideOutlinedButton(if (series) "Show one large QR code" else "QR code won\u2019t scan? Try a series of smaller ones") {
        series = !series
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
    countdown: Countdown? = null,
    probablyOver: Boolean = false,
) {
    val context = LocalContext.current
    val fingerprint = view.fingerprint
    var explain by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TimedHeading("Review before approving", countdown)
        if (probablyOver) Note(PROBABLY_OVER)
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
