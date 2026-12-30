package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Group
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.ui.logic.*

/** Which chat gets what another app shared. It lands in that chat's message box, and only Send sends it. */
@Composable
fun ShareScreen(model: AppViewModel) {
    val shared = model.shared
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val groups by model.engine.groups.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    var asking by remember { mutableStateOf<Pair<Screen, ConversationId>?>(null) }

    fun put(target: Screen, id: ConversationId, how: SharedText) = model.shareInto(target, id, how) { files ->
        // Goes on when the user looks at another chat meanwhile.
        attach(model.viewModelScope, model, context, id, files, photo = null)
    }

    fun choose(target: Screen, id: ConversationId) {
        if (shared?.text != null && model.composer(id).text.isNotBlank()) asking = target to id
        else put(target, id, SharedText.Add)
    }

    Page("Share with", model::back) { modifier ->
        Column(modifier) {
            shared?.problem?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            if (shared == null || shared.empty) {
                if (shared?.problem == null) Text("There is nothing to share.", Modifier.padding(16.dp))
                return@Column
            }
            Text(
                "Choose a chat for ${sharedSummary(shared)}. Nothing is sent until you tap Send there.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (conversations.isEmpty() && groups.isEmpty()) Text("You have no chats yet.", Modifier.padding(16.dp))
            val rows = remember(conversations, groups) { chatList(conversations, groups) }
            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.id.value.toString() }) { row ->
                    when (row) {
                        is ChatRow.Direct -> ShareRow(
                            row.summary.title, shareProblem(row.summary, shared), { Avatar(row.summary.avatar, row.summary.title) },
                        ) { choose(Screen.Chat(row.summary.id, row.summary.contact), row.summary.id) }
                        is ChatRow.Group -> ShareRow(
                            row.view.title, shareProblem(row.view, shared), { Icon(Icons.Default.Group, "Group", Modifier.size(40.dp)) },
                        ) { choose(Screen.Group(row.view.conversation), row.view.conversation) }
                    }
                }
            }
        }
    }
    asking?.let { (target, id) ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text("An unsent message is waiting") },
            text = { Text("This chat's message box already has: " + model.composer(id).text.take(200)) },
            confirmButton = {
                Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                    TextButton(onClick = { asking = null; put(target, id, SharedText.Add) }) { Label("Add below it") }
                    TextButton(onClick = { asking = null; put(target, id, SharedText.Replace) }) { Label("Replace it") }
                    TextButton(onClick = { asking = null }) { Label("Cancel") }
                }
            },
        )
    }
}

@Composable
private fun ShareRow(title: String, problem: String?, picture: @Composable () -> Unit, onChoose: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(enabled = problem == null, onClickLabel = "Choose this chat", onClick = onChoose)
            .alpha(if (problem == null) 1f else 0.6f),
        leadingContent = picture,
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = problem?.let { { Text(it) } },
    )
}
