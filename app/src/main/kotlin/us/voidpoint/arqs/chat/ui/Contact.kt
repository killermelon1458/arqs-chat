package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.errorText
import us.voidpoint.arqs.chat.ui.logic.groupsEndedWith
import us.voidpoint.arqs.chat.ui.logic.nameProblem
import us.voidpoint.arqs.chat.ui.logic.routeDescription

/** Route-only repair stays hidden until its separate security qualification (PAIR R5) passes. */
const val ROUTE_REPAIR_AVAILABLE = false

private enum class Ask { Disconnect, Block, Remove, History }

@Composable
fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
fun ContactScreen(model: AppViewModel, id: ContactId) {
    val load by remember(id) { model.engine.contact(id) }.collectAsStateWithLifecycle(Load.Loading)
    Page("Contact details", model::back) { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val current = load) {
                Load.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is Load.Failed -> Text("This contact is no longer available.")
                is Load.Data -> ContactContent(model, current.value)
            }
        }
    }
}

@Composable
private fun ContactContent(model: AppViewModel, contact: ContactView) {
    var ask by remember { mutableStateOf<Ask?>(null) }
    var deleteHistory by remember { mutableStateOf(false) }
    var nickname by remember(contact.nickname) { mutableStateOf(contact.nickname.orEmpty()) }
    var nicknameError by remember { mutableStateOf<String?>(null) }
    val name = contact.label
    val pick = rememberPicturePicker(
        { input, _ -> model.submit(Command.SetContactAvatar(contact.id, input)) { model.message = "Picture saved." } },
        { model.message = it },
    )
    Avatar(contact.avatar, name, 72)
    Heading(name)
    Text("Name they share: " + (contact.peerName ?: "none"))
    Text("Trust: " + when (contact.trust) {
        Trust.Unverified -> "Not verified"
        Trust.Verified -> "Verified by you"
        Trust.ReplacementRequired -> "Identity change needs review"
        Trust.Revoked -> "Revoked"
    })
    Text("Identity fingerprint")
    Text(contact.fingerprint ?: "Unavailable")

    OutlinedTextField(
        nickname, { nickname = it; nicknameError = null }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Label("Nickname on this device") }, isError = nicknameError != null,
        supportingText = nicknameError?.let { message -> { Text(message) } },
    )
    fun saveNickname(value: String?) {
        model.submitNickname(contact.id, value) { nicknameError = it }
    }
    WideOutlinedButton(
        "Save nickname",
        enabled = nickname.trim() != contact.nickname.orEmpty() && nickname.isNotBlank() && nameProblem(nickname) == null,
    ) { saveNickname(nickname.trim()) }
    if (contact.nickname != null) TextButton(onClick = { saveNickname(null) }) { Label("Clear nickname") }
    WideOutlinedButton(if (contact.avatar == null) "Set local picture" else "Change local picture", onClick = pick)
    if (contact.avatar != null) {
        TextButton(onClick = { model.submit(Command.SetContactAvatar(contact.id, null)) }) { Label("Clear picture") }
    }
    Note("Nickname and picture stay on this device.")

    HorizontalDivider()
    Heading("Automatic downloads")
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val own = diagnostics.chatDownloads[contact.conversation]
    Option("Use the settings for all chats", own == null) { model.submit(Command.SetDownloadLimits(contact.conversation, null)) }
    Option("Choose for this chat", own != null) {
        if (own == null) model.submit(Command.SetDownloadLimits(contact.conversation, diagnostics.downloads))
    }
    own?.let { limits -> DownloadChoices(limits) { model.submit(Command.SetDownloadLimits(contact.conversation, it)) } }
    Heading("Connection")
    Text("Status: " + routeDescription(contact.route))
    Text("Server: " + (contact.routeOrigin ?: "none"))
    if (contact.route == Route.CleanupPending) {
        WideOutlinedButton("Retry server cleanup") { model.submit(Command.RetryCleanup(contact.id)) }
    }
    if (ROUTE_REPAIR_AVAILABLE && contact.route != Route.Active) {
        WideButton("Repair link") {
            model.submit(Command.RepairRoute(contact.id)) { model.navigate(us.voidpoint.arqs.chat.ui.logic.Screen.Pairing(it)) }
        }
    } else if (contact.route == Route.Unavailable) {
        Note(
            "The server stopped listing this link. It resumes by itself if the same link returns, and " +
                "waiting messages are then sent. To give up, disconnect and pair again with New contact.",
        )
    } else if (contact.route != Route.Active) {
        Note("To restore a connection, pair with this person again with New contact.")
    }
    if (contact.route == Route.Active || contact.route == Route.Pending || contact.route == Route.Unavailable) {
        WideOutlinedButton("Disconnect") { ask = Ask.Disconnect }
    }
    SwitchRow("Mute notifications", contact.muted) { model.submit(Command.SetMute(contact.id, it)) }

    HorizontalDivider()
    WideOutlinedButton(if (contact.blocked) "Unblock" else "Block") {
        if (contact.blocked) model.submit(Command.SetBlocked(contact.id, false)) else ask = Ask.Block
    }
    WideOutlinedButton("Delete local history") { ask = Ask.History }
    WideOutlinedButton("Remove contact") { deleteHistory = false; ask = Ask.Remove }

    val groups by model.engine.groups.collectAsStateWithLifecycle()
    val leaving = groupsEndedWith(groups, contact.id).takeIf { it.isNotEmpty() }
        ?.let { " You will also leave: ${it.joinToString(", ")}." }.orEmpty()
    val dismiss = { ask = null }
    when (ask) {
        null -> Unit
        Ask.Disconnect -> Confirm(
            "Disconnect?",
            "Sending stops now and history is kept. If the server cannot be reached, cleanup stays pending and the " +
                "other side is not confirmed disconnected.",
            "Disconnect", { model.submit(Command.Disconnect(contact.id)) }, dismiss,
        )
        Ask.Block -> Confirm(
            "Block $name?", "Sending and receiving stop. History is kept.$leaving", "Block",
            { model.submit(Command.SetBlocked(contact.id, true)) }, dismiss,
        )
        Ask.History -> Confirm(
            "Delete history?", "Messages are deleted from this device only. The other person keeps their copy.",
            "Delete", { model.submit(Command.ConfirmDelete(contact.conversation, null)) }, dismiss,
        )
        Ask.Remove -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Remove $name?") },
            text = {
                Column {
                    Text("The contact is removed here. Server link removal may stay pending and is not proof that the other side knows.$leaving")
                    SwitchRow("Also delete local history", deleteHistory) { deleteHistory = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    dismiss()
                    model.submit(Command.ConfirmRemove(contact.id, deleteHistory)) { model.home() }
                }) { Label(if (deleteHistory) "Remove and delete history" else "Remove, keep history") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Label("Cancel") } },
        )
    }
}

private fun AppViewModel.submitNickname(id: ContactId, value: String?, onError: (String) -> Unit) {
    submitHandling(Command.SetNickname(id, value)) { onError(errorText(it)) }
}
