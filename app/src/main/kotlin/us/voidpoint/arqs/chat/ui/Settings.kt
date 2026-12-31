package us.voidpoint.arqs.chat.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.TransferLog
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*
import us.voidpoint.arqs.chat.updates.Updates

@Composable
private fun Choices(options: List<Pair<String, Boolean>>, onChoose: (Int) -> Unit) {
    Column(Modifier.selectableGroup()) {
        options.forEachIndexed { index, (label, selected) ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected, role = Role.RadioButton, onClick = { onChoose(index) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected, onClick = null)
                Spacer(Modifier.width(12.dp))
                Text(label)
            }
        }
    }
}

@Composable
fun SettingsScreen(model: AppViewModel) {
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val preferences by model.engine.preferences.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var name by rememberSaveable(installation.displayName) { mutableStateOf(installation.displayName.orEmpty()) }
    var server by rememberSaveable(installation.serverOrigin) { mutableStateOf(installation.serverOrigin ?: DEFAULT_SERVER) }
    var switchTo by remember { mutableStateOf<String?>(null) }
    var share by remember { mutableStateOf(false) }
    val pick = rememberPicturePicker(
        { input, _ -> model.submit(Command.SetOwnAvatar(input)) { model.message = "Picture saved." } },
        { model.message = it },
    )
    fun update(next: Preferences) = model.submit(Command.UpdatePreferences(next))
    Page("Settings", model::back) { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Heading("You")
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Label("Display name") })
            WideOutlinedButton(
                "Save name", enabled = name.trim() != installation.displayName && nameProblem(name) == null,
            ) { model.submit(Command.SetOwnName(name.trim())) }
            installation.avatar?.let { Avatar(it, installation.displayName.orEmpty(), 72) }
            WideOutlinedButton("Choose picture", onClick = pick)
            if (installation.avatar != null) {
                TextButton(onClick = { model.submit(Command.SetOwnAvatar(null)) }) { Label("Remove picture") }
            }
            Note("Your name is shared with contacts.")
            Note("Your contacts can see this picture. Photo details such as location are removed before it is sent.")
            if (installation.avatarAwaitingConsent) {
                Note("This picture has not been shared yet.")
                WideOutlinedButton("Share picture with contacts") { share = true }
            }
            Text("Your identity fingerprint")
            Text(installation.fingerprint ?: "Unavailable")
            installation.fingerprint?.let { value ->
                TextButton(onClick = { copyText(context, "Fingerprint", value) }) { Label("Copy fingerprint") }
            }

            HorizontalDivider()
            Heading("Server")
            Text("Status: " + enrollmentText(installation.enrollment))
            val origin = httpsOrigin(server)
            OutlinedTextField(
                server, { server = it }, Modifier.fillMaxWidth(), singleLine = true, isError = origin == null,
                label = { Label("Server address") },
            )
            WideOutlinedButton("Change server", enabled = origin != null && origin != installation.serverOrigin) {
                switchTo = origin
            }
            ConnectionTest(origin, model.engine::checkOwnConnection.takeIf { origin == installation.serverOrigin })
            if (installation.serverKeyLost) {
                Text(
                    "The saved server key is lost, so this phone cannot use its server account any more. " +
                        "Connecting again makes a new one. Your identity and chats stay; use Fix link with " +
                        "each contact to talk again. Links of the old account may remain on the server.",
                    color = MaterialTheme.colorScheme.error,
                )
                WideOutlinedButton("Connect again") { model.submit(Command.ConnectAgain) }
            }
            if (installation.enrollment != EnrollmentStatus.Active) {
                WideOutlinedButton("Retry enrollment") { model.submit(Command.RetryEnrollment) }
            }

            HorizontalDivider()
            Heading("Advanced")
            AdvancedLimits(model, diagnostics.limits)

            HorizontalDivider()
            Heading("Privacy and notifications")
            SwitchRow("Send read receipts", preferences.sendReadReceipts) { update(preferences.copy(sendReadReceipts = it)) }
            Note("Delivery receipts are always sent.")
            SwitchRow("Show sender and message in notifications", preferences.notificationPreviews) {
                update(preferences.copy(notificationPreviews = it))
            }
            DeliverySettings()
            Heading("Playback")
            val playback = remember(context) { Playback.of(context) }
            SwitchRow("Keep playing in the background", playback.background) { playback.keepInBackground(it) }
            Note(
                "Off: video and audio pause when you leave the player. On: they go on, with controls in the " +
                    "notification and on the lock screen. Names show there only if notifications may show sender " +
                    "and message.",
            )
            Heading("Automatic downloads")
            DownloadChoices(diagnostics.downloads) { model.submit(Command.SetDownloadLimits(null, it)) }
            if (BuildConfig.GROUP_FILES) {
                Heading("Automatic downloads in groups")
                DownloadChoices(diagnostics.groupDownloads, group = true) {
                    model.submit(Command.SetDownloadLimits(null, it, groups = true))
                }
            }

            if (diagnostics.held.isNotEmpty()) {
                HorizontalDivider()
                Heading("Blocked and removed")
                Note("Unblocking does not restore trust or a connection. Pair again to talk.")
                diagnostics.held.forEach { held ->
                    Text(held.label)
                    Note(held.fingerprint.chunked(4).joinToString(" "))
                    if (held.blocked) {
                        TextButton(onClick = { model.submit(Command.SetBlocked(held.id, false)) }) { Label("Unblock") }
                    }
                    if (held.cleanupPending) {
                        Note("Removing its server link or saved keys is not finished.")
                        TextButton(onClick = { model.submit(Command.RetryCleanup(held.id)) }) { Label("Retry cleanup") }
                    }
                }
            }

            HorizontalDivider()
            Heading("Light or dark")
            Choices(Appearance.entries.map { it.name to (preferences.appearance == it) }) {
                update(preferences.copy(appearance = Appearance.entries[it]))
            }
            Heading("Color theme")
            val themes = themeChoices()
            Choices(themes.map { it.first to (palette(preferences.accent)?.id == it.second) }) {
                update(preferences.copy(accent = themes[it].second))
            }

            HorizontalDivider()
            Heading("Diagnostics")
            Text("Server connection: " + enrollmentText(diagnostics.enrollment))
            diagnostics.connection?.let { Text(connectionText(it), color = MaterialTheme.colorScheme.error) }
            diagnostics.connectionDetails?.let { details ->
                TextButton(onClick = { copyText(context, "Connection details", connectionDetailsReport(details)) }) {
                    Label("Copy connection details")
                }
            }
            Text("Last successful send: " + timeText(diagnostics.lastSentAt))
            Text("Last successful receive: " + timeText(diagnostics.lastReceivedAt))
            diagnostics.problem?.let { Text(problemText(it), color = MaterialTheme.colorScheme.error) }
            diagnostics.lastProblem?.let { Text("Last error: " + problemText(it) + " (" + timeText(it.at) + ")") }
            TextButton(onClick = {
                copyText(
                    context, "Diagnostics",
                    diagnosticsReport(diagnostics, BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, TransferLog.lines(context) + TransferLog.steps(context)),
                )
            }) { Label("Copy diagnostics") }
            TransferLog.lines(context).lastOrNull()?.let { Text("Last transfer stall: $it") }
            diagnostics.error?.let { Text("Last problem: " + errorText(it) + " (" + it.code.name + ")") }
            if (diagnostics.lostMessages > 0) {
                Text("Received data lost before it could be read: " + diagnostics.lostMessages)
                TextButton(onClick = { model.submit(Command.AcknowledgeLostMessages(diagnostics.lossMark)) }) { Label("Dismiss loss record") }
            }
            if (diagnostics.linksLeftBehind > 0) Text(linksLeftText(diagnostics.linksLeftBehind))
            if (diagnostics.setAsidePairings > 0) Text(setAsideText(diagnostics.setAsidePairings))
            diagnostics.unreadablePairings.map(::unreadableText).distinct().forEach { Text(it) }
            if (diagnostics.waitingMessages > 0) {
                Text("Received data waiting for a pairing to finish: " + diagnostics.waitingMessages)
            }
            Note("A reachable server does not mean a contact is online.")

            HorizontalDivider()
            val updates = remember(context) { Updates.of(context) }
            val found by updates.state.collectAsStateWithLifecycle()
            UpdateSettings(
                found, { Updates.checkNow(updates) }, { release -> openRelease(context, release) { model.message = it } },
                updates::setAutomatic, updates::setWanted,
            )
            Column {
                Text("ARQS Chat version ${BuildConfig.VERSION_NAME}")
                Text("Commit ${BuildConfig.COMMIT}", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    switchTo?.let { target ->
        Confirm(
            "Change server?",
            "The links to your contacts on the current server end. Each contact has to change to the new server too, and then the two " +
                "of you use Fix link in your chat. You don't have to pair again, and your chats stay.",
            "Change", { model.submit(Command.ConfirmServerSwitch(target)) }, { switchTo = null },
        )
    }
    if (share) {
        AlertDialog(
            onDismissRequest = { share = false },
            title = { Text("Share your picture?") },
            text = { Text("Your verified contacts will receive it.") },
            confirmButton = {
                TextButton(onClick = {
                    share = false
                    model.submit(Command.ShareAvatar)
                }) { Label("Share") }
            },
            dismissButton = { TextButton(onClick = { share = false }) { Label("Not now") } },
        )
    }
}

private fun enrollmentText(status: EnrollmentStatus) = when (status) {
    EnrollmentStatus.Unconfigured -> "Not configured"
    EnrollmentStatus.Pending -> "Enrolling"
    EnrollmentStatus.Active -> "Enrolled"
    EnrollmentStatus.Unreachable -> "Not connected yet"
    EnrollmentStatus.Uncertain -> "Unconfirmed"
}
