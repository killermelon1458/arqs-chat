package us.voidpoint.arqs.chat.ui

import android.os.Build
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.ui.logic.diagnosticsReport
import us.voidpoint.arqs.chat.ui.logic.problemText
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.Command
import us.voidpoint.arqs.chat.contract.IncompletePairing
import us.voidpoint.arqs.chat.contract.UnreadablePairing
import us.voidpoint.arqs.chat.ui.logic.connectionText

/** Losses and stored state the user must be told about. */
@Composable
fun Notices(model: AppViewModel) {
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<UnreadablePairing?>(null) }
    var incomplete by remember { mutableStateOf<IncompletePairing?>(null) }
    var confirmLost by remember { mutableStateOf<Set<String>?>(null) }
    val lost = diagnostics.lostKeyPairings
    if (diagnostics.lostMessages > 0) {
        Notice(
            "Some received data could not be delivered and was lost (${diagnostics.lostMessages}). " +
                "Ask your contacts to send again if something is missing.",
            "Dismiss",
        ) { model.submit(Command.AcknowledgeLostMessages(diagnostics.lostMessages)) }
    }
    diagnostics.limits.refusedPacketKib?.let { Notice(refusedPacketText(it), null) {} }
    if (lost.isNotEmpty()) {
        Notice("Saved pairings whose protection key is lost: ${lost.size}. New pairing may be blocked.", "Set aside") {
            confirmLost = lost
        }
    }
    diagnostics.unreadablePairings.filterNot { it.rowId in lost }.forEach { pairing ->
        val action = if (pairing.canSetAside) "Set aside" else null
        Notice(
            if (pairing.keyLost) "A saved pairing can no longer be read because its key is lost."
            else "A saved pairing cannot be read right now.",
            action,
        ) { confirm = pairing }
    }
    diagnostics.incompletePairings.forEach { pairing ->
        Notice(
            "A pairing you approved was not completed, so this person is not in your chats. Fingerprint: " +
                pairing.fingerprint,
            "Resolve",
        ) { incomplete = pairing }
    }
    incomplete?.let { pairing ->
        IncompletePairingDialog(model, pairing) { incomplete = null }
    }
    if (diagnostics.linksLeftBehind > 0) {
        Notice("A server link from an earlier pairing may remain (${diagnostics.linksLeftBehind}).", null) {}
    }
    if (diagnostics.setAsidePairings > 0) {
        Notice(
            "Pairings set aside: ${diagnostics.setAsidePairings}. Trust or server links they made may remain.",
            null,
        ) {}
    }
    confirmLost?.let { rows ->
        Confirm(
            "Set aside ${rows.size} saved pairing(s)?",
            "These pairings cannot be recovered and must be started again. Trust they may have created is not " +
                "revoked, and a server link they made may remain and cannot be identified.",
            "Set aside", { model.submit(Command.SetAsideLostKeyPairings(rows)) }, { confirmLost = null },
        )
    }
    confirm?.let { pairing ->
        Confirm(
            "Set aside this pairing?",
            if (pairing.keyLost) "The pairing is given up and must be started again. A server link it made may remain."
            else "The stored pairing is moved aside and will not be used. Trust it may have created is not " +
                "revoked, and a server link it made may remain.",
            "Set aside", { model.submit(Command.SetAsidePairing(pairing.rowId, pairing.keyLost)) }, { confirm = null },
        )
    }
}

@Composable
private fun IncompletePairingDialog(model: AppViewModel, pairing: IncompletePairing, dismiss: () -> Unit) {
    var removing by remember { mutableStateOf(false) }
    if (removing) {
        Confirm(
            "Remove this trust?",
            "Messages from this fingerprint are no longer accepted. To talk to this person you must pair again.",
            "Remove trust",
            { model.submit(Command.RemoveIncompleteTrust(pairing.id, pairing.fingerprint)) }, dismiss,
        )
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Incomplete pairing") },
        text = {
            Text(
                "Fingerprint: " + pairing.fingerprint + "\n\n" +
                    (if (pairing.canFinish) "You can finish it, or remove the trust."
                    else "It cannot be finished because its saved approval is gone.") +
                    " To replace it, pair with this person again: trusting the same fingerprint replaces it.",
            )
        },
        confirmButton = {
            if (pairing.canFinish) {
                TextButton(onClick = { dismiss(); model.submit(Command.FinishIncompletePairing(pairing.id)) }) {
                    Label("Finish")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { removing = true }) { Label("Remove trust") }
            TextButton(onClick = dismiss) { Label("Close") }
        },
    )
}

@Composable
fun ConnectionNotice(model: AppViewModel) {
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val details = diagnostics.connectionDetails
    if (diagnostics.reconnecting) {
        Text("Reconnecting", Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
    } else if (diagnostics.connection != null) {
        Notice(connectionText(diagnostics.connection!!), details?.let { "Copy details" }) {
            copyText(context, "Connection details", connectionDetailsReport(details.orEmpty()))
        }
    } else diagnostics.problem?.let {
        Notice(problemText(it), "Copy diagnostics") {
            copyText(context, "Diagnostics", diagnosticsReport(diagnostics, BuildConfig.VERSION_NAME, Build.VERSION.RELEASE))
        }
    }
}

@Composable
internal fun Notice(text: String, action: String?, onAction: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(text)
            action?.let { TextButton(onClick = onAction) { Label(it) } }
        }
    }
}
