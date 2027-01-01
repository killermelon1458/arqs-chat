package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

private enum class Ask { Block, Remove }

/** In dialogs and the first setup. The settings pages have [SwitchTile]. */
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

/** Everything about the person. What applies to the chat is in the chat settings. */
@Composable
fun ContactScreen(model: AppViewModel, id: ContactId) {
    val load by remember(id) { model.engine.contact(id) }.collectAsStateWithLifecycle(Load.Loading)
    val contact = (load as? Load.Data)?.value ?: return SettingsPage("Contact", model::back) {
        if (load is Load.Loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Text("This contact is no longer available.")
    }
    WithPictureEditor(model, id.value.toString(), contact.label) { pick -> ContactPage(model, contact, pick) }
}

@Composable
private fun ContactPage(model: AppViewModel, contact: ContactView, pick: () -> Unit) {
    val id = contact.id
    val context = LocalContext.current
    var ask by remember { mutableStateOf<Ask?>(null) }
    val saved = contact.nickname.orEmpty()
    var nickname by rememberSaveable(saved) { mutableStateOf(saved) }
    var refused by remember { mutableStateOf<String?>(null) }
    fun saveNickname(value: String?) = model.submitHandling(Command.SetNickname(id, value)) { refused = errorText(it) }
    SettingsPage("Contact", rememberLeave(model, nickname.trim() != saved) { nickname = saved }) {
        BigAvatar(contact.avatar, contact.label)
        Text(
            contact.label, Modifier.fillMaxWidth().semantics { heading() }, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
        )
        Tiles("Person") {
            row { InfoRow("Name they share: " + (contact.peerName ?: "none"), icon = Icons.Outlined.Person) }
            row { InfoRow("Trust: " + trustText(contact.trust), icon = Icons.Outlined.VerifiedUser) }
            row { Fingerprint("Identity fingerprint", contact.fingerprint) }
        }
        Tiles("Only on this device", "Nickname and picture stay on this device.") {
            row {
                ContentRow {
                    SettingsField("Nickname on this device", nickname, refused ?: nickname.takeIf { it.isNotEmpty() }?.let(::nameProblem)) {
                        nickname = it
                        refused = null
                    }
                    WideOutlinedButton(
                        "Save nickname", enabled = nickname.trim() != saved && nickname.isNotBlank() && nameProblem(nickname) == null,
                    ) { saveNickname(nickname.trim()) }
                }
            }
            if (contact.nickname != null) row {
                ActionRow("Clear nickname", icon = Icons.AutoMirrored.Outlined.Backspace) { saveNickname(null) }
            }
            val own = contact.avatar.takeIf { contact.ownChoice }
            if (own != null) row {
                ActionRow("Adjust picture", icon = Icons.Outlined.Crop) { model.pictures.adjust(context, own, id.value.toString()) }
            }
            row { ActionRow(if (own == null) "Set local picture" else "Change local picture", icon = Icons.Outlined.PhotoCamera, onClick = pick) }
            if (own != null) row {
                ActionRow("Clear picture", icon = Icons.Outlined.HideImage) { model.submit(Command.SetContactAvatar(id, null)) }
            }
        }
        Spacer(Modifier.height(12.dp))
        Tiles {
            row {
                ActionRow(if (contact.blocked) "Unblock" else "Block", icon = Icons.Outlined.Block) {
                    if (contact.blocked) model.submit(Command.SetBlocked(id, false)) else ask = Ask.Block
                }
            }
            row { ActionRow("Remove contact", icon = Icons.Outlined.PersonRemove, destroys = true) { ask = Ask.Remove } }
        }
    }
    ask?.let { ContactQuestion(model, contact, it) { ask = null } }
}

@Composable
private fun ContactQuestion(model: AppViewModel, contact: ContactView, ask: Ask, dismiss: () -> Unit) {
    val name = contact.label
    var deleteHistory by remember { mutableStateOf(false) }
    val groups by model.engine.groups.collectAsStateWithLifecycle()
    val leaving = groupsEndedWith(groups, contact.id).takeIf { it.isNotEmpty() }
        ?.let { " You will also leave: ${it.joinToString(", ")}." }.orEmpty()
    when (ask) {
        Ask.Block -> Confirm(
            "Block $name?", "Sending and receiving stop. History is kept.$leaving", "Block",
            { model.submit(Command.SetBlocked(contact.id, true)) }, dismiss,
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
