package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** A settings page about one contact, or that the contact is gone. */
@Composable
fun ContactPage(model: AppViewModel, title: String, id: ContactId, content: @Composable ColumnScope.(ContactView) -> Unit) {
    val load by remember(id) { model.engine.contact(id) }.collectAsStateWithLifecycle(Load.Loading)
    val contact = (load as? Load.Data)?.value ?: return SettingsPage(title, model::back) {
        if (load is Load.Loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Text("This contact is no longer available.")
    }
    SettingsPage(title, model::back) { content(contact) }
}

/** What applies to this chat. Everything about the person is on the contact page. */
@Composable
fun ChatSettingsScreen(model: AppViewModel, id: ContactId) {
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    var delete by remember { mutableStateOf(false) }
    ContactPage(model, "Chat settings", id) { contact ->
        if (canFixLink(contact) && contact.route != Route.Active) Tiles(urgent = true) {
            row {
                NavRow("Fix link", sendGate(contact.trust, contact.route, contact.blocked).reason, icon = Icons.Outlined.LinkOff) {
                    model.navigate(Screen.FixLink(id))
                }
            }
        }
        Tiles {
            row {
                NavRow(
                    contact.label, if (contact.blocked) "Blocked" else trustText(contact.trust),
                    leading = { Avatar(contact.avatar, contact.label, 56) }, opens = "Open the contact",
                ) { model.navigate(Screen.Contact(id)) }
            }
        }
        Tiles("Notifications") {
            row {
                SwitchTile("Mute notifications", contact.muted, icon = Icons.Outlined.NotificationsOff) { model.submit(Command.SetMute(id, it)) }
            }
        }
        Tiles("Files") {
            row {
                NavRow(
                    "Automatic downloads", diagnostics.chatDownloads[contact.conversation]?.let(::limitsText) ?: "Same as all chats",
                    icon = Icons.Outlined.Download,
                ) { model.navigate(Screen.Downloads(contact.conversation, false)) }
            }
        }
        Tiles("Connection") {
            row {
                NavRow("Connection", routeDescription(contact.route), icon = Icons.Outlined.Link) { model.navigate(Screen.ChatConnection(id)) }
            }
        }
        Spacer(Modifier.height(12.dp))
        Tiles { row { ActionRow("Delete local history", icon = Icons.Outlined.DeleteForever, destroys = true) { delete = true } } }
        if (delete) Confirm(
            "Delete history?", "Messages are deleted from this device only. The other person keeps their copy.",
            "Delete", { model.submit(Command.ConfirmDelete(contact.conversation, null)) }, { delete = false },
        )
    }
}

@Composable
fun ChatConnectionScreen(model: AppViewModel, id: ContactId) {
    var disconnect by remember { mutableStateOf(false) }
    ContactPage(model, "Connection", id) { contact ->
        Tiles {
            row { InfoRow("Status: " + routeDescription(contact.route), icon = if (contact.route == Route.Active) Icons.Outlined.Link else Icons.Outlined.LinkOff) }
            row { InfoRow("Server: " + (contact.routeOrigin ?: "none"), icon = Icons.Outlined.Dns) }
            if (contact.route == Route.CleanupPending) row {
                ActionRow("Retry server cleanup", icon = Icons.Outlined.CleaningServices) { model.submit(Command.RetryCleanup(id)) }
            }
        }
        if (contact.trust != Trust.Verified) Tiles {
            row { InfoRow("To write to this person again, pair with them again with New contact.", icon = Icons.Outlined.PersonAdd) }
        } else if (canFixLink(contact)) Tiles(note = "If messages no longer arrive, Fix link connects you again without a new pairing.") {
            row { NavRow("Fix link", icon = Icons.Outlined.Build) { model.navigate(Screen.FixLink(id)) } }
        }
        if (contact.route == Route.Active || contact.route == Route.Pending || contact.route == Route.Unavailable) Tiles {
            row { ActionRow("Disconnect", "Sending stops and history is kept", icon = Icons.Outlined.LinkOff) { disconnect = true } }
        }
        if (disconnect) Confirm(
            "Disconnect?",
            "Sending stops now and history is kept. If the server cannot be reached, cleanup stays pending and the " +
                "other side is not confirmed disconnected.",
            "Disconnect", { model.submit(Command.Disconnect(id)) }, { disconnect = false },
        )
    }
}

/** What applies to this group's chat. Its name and people are on the group page. */
@Composable
fun GroupSettingsScreen(model: AppViewModel, id: ConversationId) {
    val view = groupView(model, id)
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    var ask by remember { mutableStateOf<GroupAsk?>(null) }
    SettingsPage("Group settings", model::back) {
        if (view == null) return@SettingsPage Text("This group is not on this device.")
        Tiles {
            row {
                NavRow(view.title, "${view.members.size} people", icon = Icons.Outlined.Group, opens = "Open the group page") {
                    model.navigate(Screen.GroupDetails(id))
                }
            }
        }
        Tiles("Notifications") {
            row {
                SwitchTile("Mute notifications", view.muted, icon = Icons.Outlined.NotificationsOff) { model.submit(Command.SetGroupMute(id, it)) }
            }
        }
        if (BuildConfig.GROUP_FILES && view.state == GroupState.Active) Tiles("Files") {
            row {
                NavRow(
                    "Automatic downloads", diagnostics.chatDownloads[id]?.let(::limitsText) ?: "Same as all groups", icon = Icons.Outlined.Download,
                ) { model.navigate(Screen.Downloads(id, true)) }
            }
        }
        if (hasChat(view.state) || isOver(view.state)) {
            Spacer(Modifier.height(12.dp))
            Tiles {
                if (hasChat(view.state)) row {
                    ActionRow("Delete local history", icon = Icons.Outlined.DeleteForever, destroys = true) { ask = GroupAsk.History }
                }
                if (isOver(view.state)) row { DeleteGroup { ask = GroupAsk.Delete } }
            }
        }
        GroupQuestion(model, view, ask) { ask = null }
    }
}

@Composable
internal fun DeleteGroup(onClick: () -> Unit) =
    ActionRow("Delete group", icon = Icons.Outlined.Delete, destroys = true, onClick = onClick)
