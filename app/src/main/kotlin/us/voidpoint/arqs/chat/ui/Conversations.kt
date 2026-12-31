package us.voidpoint.arqs.chat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.updates.Updates
import us.voidpoint.arqs.chat.ui.logic.*

@Composable
fun ConversationsScreen(model: AppViewModel) {
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val groups by model.engine.groups.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize()) {
        Page(
            "ARQS Chat", null,
            actions = {
                IconButton(onClick = { model.navigate(Screen.Settings) }, Modifier.size(48.dp)) { Icon(Icons.Default.Settings, "Settings") }
            },
        ) { modifier ->
            Column(modifier) {
                OfflineBanner(installation.enrollment)
                ConnectionNotice(model)
                Notices(model)
                DeliveryNotices()
                val context = LocalContext.current
                val updates = remember(context) { Updates.of(context) }
                val found by updates.state.collectAsStateWithLifecycle()
                UpdateNotice(
                    found, { release -> openRelease(context, release) { model.message = it } }, updates::notNow,
                )
                PairingEntries(model)
                if (conversations.isEmpty() && groups.isEmpty()) {
                    Text("No chats yet. Tap the plus button to add someone. They need ARQS Chat on their phone too, and you scan a code " +
                                "on each other's phones.", Modifier.padding(24.dp))
                } else {
                    val rows = remember(conversations, groups) { chatList(conversations, groups) }
                    // The last chat can be scrolled clear of the buttons.
                    LazyColumn(Modifier.fillMaxSize().testTag("chats"), contentPadding = PaddingValues(bottom = 88.dp)) {
                        items(rows, key = { it.id.value.toString() }) { row ->
                            when (row) {
                                is ChatRow.Direct -> ConversationRow(row.summary) {
                                    model.navigate(Screen.Chat(row.summary.id, row.summary.contact))
                                }
                                is ChatRow.Group -> GroupRow(row.view) { model.navigate(Screen.Group(row.view.conversation)) }
                            }
                        }
                    }
                }
            }
        }
        ListButtons(
            onSearch = { model.navigate(Screen.Search) },
            onContact = { model.navigate(Screen.NewChat) },
            onGroup = if (model.engine.groupsAvailable) { { model.navigate(Screen.NewGroup()) } } else null,
        )
    }
}

/** Search and plus at the bottom right. Plus opens the choice of what to add; without groups there is none. */
@Composable
fun BoxScope.ListButtons(onSearch: () -> Unit, onContact: () -> Unit, onGroup: (() -> Unit)?) {
    var open by rememberSaveable { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 45f else 0f, label = "plus")
    val choose = { action: () -> Unit -> { open = false; action() } }
    BackHandler(open) { open = false }
    if (open) {
        // A tap anywhere else closes the menu and does nothing else.
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { open = false } }
                .semantics { onClick("Close menu") { open = false; true } },
        )
    }
    Column(
        Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(16.dp),
        horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AnimatedVisibility(
            open && onGroup != null,
            enter = fadeIn() + scaleIn(transformOrigin = TransformOrigin(1f, 1f)),
            exit = fadeOut() + scaleOut(transformOrigin = TransformOrigin(1f, 1f)),
        ) {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AddChoice("New contact", Icons.Default.PersonAdd, choose(onContact))
                AddChoice("New group", Icons.Default.GroupAdd, choose(onGroup ?: {}))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FloatingActionButton(
                choose(onSearch), shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ) { Icon(Icons.Default.Search, "Search") }
            FloatingActionButton(
                { if (onGroup == null) onContact() else open = !open }, shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.primary,
            ) {
                Icon(
                    Icons.Default.Add,
                    if (onGroup == null) "New contact" else if (open) "Close menu" else "New contact or group",
                    Modifier.rotate(turn),
                )
            }
        }
    }
}

@Composable
private fun AddChoice(text: String, icon: ImageVector, onClick: () -> Unit) {
    // Not the extended floating button, whose fixed height would cut large text.
    Button(
        onClick, Modifier.heightIn(min = 56.dp), shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 6.dp),
    ) {
        Icon(icon, null)
        Spacer(Modifier.width(12.dp))
        Label(text)
    }
}

@Composable
fun OfflineBanner(enrollment: EnrollmentStatus) {
    val text = when (enrollment) {
        EnrollmentStatus.Uncertain -> "The server has not confirmed this phone yet. Check Settings."
        else -> return
    }
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
        Text(text, Modifier.fillMaxWidth().padding(12.dp))
    }
}

@Composable
fun ConversationRow(row: ConversationSummary, onOpen: () -> Unit) {
    val context = routeContext(row.trust, row.route)
    val status = delivery(Direction.Outgoing, row.outgoingEvidence, null).takeIf { row.outgoingEvidence != null }
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Open chat", onClick = onOpen).semantics(mergeDescendants = true) {},
        leadingContent = { Avatar(row.avatar, row.title) },
        headlineContent = {
            Text(
                row.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (row.unread > 0) FontWeight.Bold else null,
            )
        },
        supportingContent = {
            Column {
                Text(preview(row), maxLines = 2, overflow = TextOverflow.Ellipsis)
                context?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                row.updatedAt?.let { Text(timeLabel(it, Instant.now())) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.muted) Icon(Icons.Default.NotificationsOff, "Muted", Modifier.size(18.dp))
                    status?.let { DeliveryIcon(it) }
                    if (row.unread > 0) Badge { Text("${row.unread} unread") }
                }
            }
        },
    )
}

@Composable
fun GroupRow(view: GroupView, onOpen: () -> Unit) {
    val status = view.outgoingEvidence?.let { delivery(Direction.Outgoing, it, null) }
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Open group", onClick = onOpen).semantics(mergeDescendants = true) {},
        leadingContent = { Icon(Icons.Default.Group, "Group", Modifier.size(40.dp)) },
        headlineContent = {
            Text(
                view.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (view.unread > 0 || view.state == GroupState.Invited) FontWeight.Bold else null,
            )
        },
        supportingContent = { Text(groupPreview(view), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                Text(timeLabel(view.updatedAt, Instant.now()))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (view.muted) Icon(Icons.Default.NotificationsOff, "Muted", Modifier.size(18.dp))
                    status?.let { DeliveryIcon(it) }
                    if (view.unread > 0) Badge { Text("${view.unread} unread") }
                }
            }
        },
    )
}

@Composable
fun SearchScreen(model: AppViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    var limit by rememberSaveable(text) { mutableIntStateOf(50) }
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val groups by model.engine.groups.collectAsStateWithLifecycle()
    val result by remember(text, limit) {
        if (text.isBlank()) null else model.engine.search(SearchQuery(text, null, limit))
    }.let { flow -> flow?.collectAsStateWithLifecycle(Load.Loading) ?: remember { mutableStateOf(null) } }
    Page("Search", model::back) { modifier ->
        Column(modifier.padding(horizontal = 16.dp)) {
            OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth().then(rememberFirstFocus()), singleLine = true,
                label = { Label("Search contacts and messages") },
            )
            // Contact names are matched here; message text is searched by the engine.
            val contacts = if (text.isBlank()) emptyList() else
                conversations.filter { it.title.contains(text.trim(), ignoreCase = true) }
            val load = result
            val named = contacts.map { it.id }.toSet()
            val hits = (load as? Load.Data)?.value?.hits.orEmpty()
                .filterNot { it.message == null && it.conversation in named }
                .distinctBy { Triple(it.conversation, it.message, it.order) }
            LazyColumn(Modifier.fillMaxSize()) {
                items(contacts, key = { "c" + it.id.value }) { row ->
                    ListItem(
                        { Text(row.title) }, Modifier.clickable { model.replace(Screen.Chat(row.id, row.contact)) },
                        supportingContent = { Text("Contact") },
                    )
                }
                items(hits, key = { "m" + it.conversation.value + it.message?.value + "/" + it.order }) { hit ->
                    val row = conversations.find { it.id == hit.conversation }
                    val group = groups.find { it.conversation == hit.conversation }
                    if (group != null) {
                        ListItem(
                            { Text(group.title) },
                            Modifier.clickable { model.replace(Screen.Group(group.conversation, hit.message, hit.order)) },
                            supportingContent = { Text(hit.preview, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        )
                    } else if (row != null) {
                        ListItem(
                            { Text(row.title) },
                            Modifier.clickable { model.replace(Screen.Chat(row.id, row.contact, hit.message, hit.order)) },
                            supportingContent = { Text(hit.preview, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
                item {
                    when {
                        load is Load.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        load is Load.Failed -> Text(errorText(load.error), color = MaterialTheme.colorScheme.error)
                        load is Load.Data && load.value.next != null && limit < 100 ->
                            TextButton(onClick = { limit = 100 }) { Label("Show more") }
                        load is Load.Data && load.value.next != null -> Note("Refine the search to see more results.")
                        load != null && hits.isEmpty() && contacts.isEmpty() -> Text("No results.")
                    }
                }
            }
        }
    }
}
