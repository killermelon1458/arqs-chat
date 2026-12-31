package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.TransferService
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** Fingerprint to local label, for the writer of a quoted message. */
val LocalMemberNames = compositionLocalOf<Map<String, String>> { emptyMap() }

@Composable
private fun groupView(model: AppViewModel, id: ConversationId): GroupView? {
    val groups by model.engine.groups.collectAsStateWithLifecycle()
    return groups.find { it.conversation == id }
}

@Composable
fun GroupScreen(model: AppViewModel, screen: Screen.Group) {
    val view = groupView(model, screen.id)
    when {
        view == null -> Page("Group", model::back) { modifier ->
            Text("This group is not on this device.", modifier.padding(20.dp))
        }
        hasChat(view.state) -> GroupChat(model, screen, view)
        else -> GroupDetailsScreen(model, screen.id)
    }
}

@Composable
private fun GroupChat(model: AppViewModel, screen: Screen.Group, view: GroupView) {
    var pages by rememberSaveable { mutableIntStateOf(1) }
    val history by remember(screen.id, pages) { pagedHistory(model.engine, screen.id, pages) }
        .collectAsStateWithLifecycle(History())
    var shown by remember { mutableStateOf(History()) }
    if (!history.loading) shown = history
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val composer = model.composer(screen.id)
    val files = rememberChatFiles(model, screen.id, diagnostics.chatDownloads[screen.id] ?: diagnostics.groupDownloads)
    val pending = model.attachments[screen.id].orEmpty()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(screen.id) { TransferService.clearEnded(context.applicationContext, screen.id.value.toString()) }
    var delete by remember { mutableStateOf<Message?>(null) }
    var resending by remember { mutableStateOf<Message?>(null) }
    var menu by remember { mutableStateOf(false) }
    var held by remember { mutableStateOf<Pair<String, IntRect>?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    val selectedText = remember { mutableStateOf<MessageId?>(null) }
    var jumpTo by rememberSaveable { mutableStateOf(screen.target?.let { jump(it, screen.targetOrder) }) }
    var highlighted by rememberSaveable { mutableStateOf<String?>(null) }
    val members = view.members.associateBy { it.fingerprint }
    val names = view.members.associate { it.fingerprint to if (it.isSelf) "you" else it.label }
    fun nameOf(fingerprint: String?) = fingerprint?.let { members[it]?.label ?: it.take(8) }.orEmpty()

    LaunchedEffect(jumpTo, shown) {
        val wanted = jumpTo ?: return@LaunchedEffect
        val index = shown.messages.indexOfFirst { isJumpTarget(it, wanted) }
        when {
            index >= 0 -> {
                list.scrollToItem(index)
                highlighted = shown.messages[index].order.toString()
                jumpTo = null
            }
            shown.loading -> Unit
            shown.older -> pages++
            else -> {
                model.message = "The original message is not available."
                jumpTo = null
            }
        }
    }
    FollowNewest(list, shown.messages)
    MarkVisible(model, screen.id, list, shown.messages)

    val closed = groupBlockedText(view)
    Scaffold(
        topBar = {
            @OptIn(ExperimentalMaterial3Api::class)
            TopAppBar(
                colors = barColors(),
                title = {
                    Row(
                        Modifier.fillMaxWidth().clickable(onClickLabel = "Group details") {
                            model.navigate(Screen.GroupDetails(screen.id))
                        }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Group, null)
                        Spacer(Modifier.width(8.dp))
                        Text(view.title, maxLines = 1)
                    }
                },
                navigationIcon = { BackButton(model::back) },
                actions = {
                    IconButton(onClick = { menu = true }, Modifier.size(48.dp)) {
                        Icon(Icons.Default.MoreVert, "Chat options")
                    }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Label("Group details") }, {
                            menu = false
                            model.navigate(Screen.GroupDetails(screen.id))
                        })
                    }
                },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
                closed?.let {
                    Text(
                        it, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (view.state == GroupState.Active) {
                    val original = composer.replyTo?.let { id ->
                        shown.messages.find { it.id == id && it.sender == composer.replySender }
                    }
                    ComposerBar(
                        text = composer.text,
                        reply = composer.replyTo?.let {
                            "${nameOf(composer.replySender)}: ${original?.text ?: "Original message"}"
                        },
                        replyThumbnail = original?.let { rememberPhoto(model, screen.id, it) },
                        canSend = !composer.inFlight && if (pending.isEmpty()) view.canSend && composer.text.isNotBlank()
                        else view.canSendFiles && pending.all { it.ready },
                        onText = { model.edit(screen.id, it, composer.replyTo, composer.replySender) },
                        onCancelReply = { model.edit(screen.id, composer.text, null) },
                        onSend = {
                            files.send(pending, view.members.count { !it.isSelf && it.answer == GroupAnswer.Accepted })
                        },
                        canAttach = view.canSendFiles,
                        onAttachPhoto = files.attach.photo,
                        onAttachFile = files.attach.file,
                        attachDisabledButTappable = view.canSend && !view.canSendFiles,
                        onAttachUnavailable = { model.message = "Nobody in this group can receive files yet." },
                        waiting = pending,
                        onRemove = { model.removeAttachment(screen.id, it) },
                        voice = rememberVoice(model, screen.id, BuildConfig.VOICE && BuildConfig.GROUP_FILES),
                        attachments = BuildConfig.GROUP_FILES,
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                OfflineBanner(installation.enrollment)
                ConnectionNotice(model)
                history.error?.let { Text(errorText(it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                if (shown.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!shown.loading && shown.messages.isEmpty()) Text("No messages yet.", Modifier.padding(16.dp))
                CompositionLocalProvider(LocalSelectedText provides selectedText, LocalMemberNames provides names) {
                    if (!shown.loading) LazyColumn(
                        Modifier.fillMaxSize().testTag("history"), state = list, reverseLayout = true,
                    ) {
                        itemsIndexed(shown.messages, key = { _, it -> messageKey(it) }) { index, message ->
                            val older = shown.messages.getOrNull(index + 1)
                            Column {
                                if (startsDay(older?.timestamp, message.timestamp)) DaySeparator(message.timestamp)
                                if (message.notice != null) {
                                    Text(
                                        "${nameOf(message.sender)} left the group",
                                        Modifier.fillMaxWidth().padding(8.dp), textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    return@Column
                                }
                                val outgoing = message.direction == Direction.Outgoing
                                val key = messageKey(message)
                                val member = members[message.sender]
                                val avatar = conversations.find { it.contact == member?.contact }?.avatar
                                // Named at the start of each run of one person's messages.
                                if (!outgoing && (older == null || older.sender != message.sender || older.notice != null)) {
                                    Text(
                                        nameOf(message.sender), Modifier.padding(start = 16.dp, top = 4.dp),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                MessageBubble(
                                    message,
                                    picture = if (outgoing) PictureSlot.None else PictureSlot.Picture,
                                    avatar = avatar,
                                    name = nameOf(message.sender),
                                    highlighted = highlighted == message.order.toString(),
                                    sendAllowed = view.canSend,
                                    onRetry = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                                    onRepair = { model.navigate(Screen.GroupDetails(screen.id)) },
                                    onJump = { jumpTo = it.value.toString() },
                                    onMenu = { held = key to it },
                                    onRemoveReaction = {
                                        model.submit(Command.React(screen.id, message.id, message.order, null))
                                    },
                                    photo = rememberPhoto(model, screen.id, message),
                                    video = rememberVideo(model, screen.id, message),
                                    audio = files.audio(message, view.title),
                                    quoted = quotedPhoto(model, screen.id, shown.messages, message),
                                    onOpenPhoto = { files.view(message) },
                                    onOpenFile = { menu -> files.open(message, menu) },
                                    onDownload = { files.download(message) },
                                    onUseMobileData = { files.useMobileData(message) },
                                    onPause = { files.pause(message) },
                                    onResume = { files.resume(message) },
                                    onCancel = { files.cancel(message) },
                                    onSendAgain = {
                                        if (message.attachment == null) resending = message
                                        else model.submit(Command.RetryMessage(screen.id, message.id))
                                    },
                                    reconnecting = diagnostics.reconnecting || diagnostics.connection != null,
                                )
                                deliveryCount(message)?.let {
                                    Text(
                                        it,
                                        // The space below the line belongs to it, so that it is easy to hit.
                                        Modifier.fillMaxWidth()
                                            .clickable(onClickLabel = "Open the list of recipients", role = Role.Button) { info = key }
                                            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
                                        textAlign = TextAlign.End, style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                        if (shown.older) item { TextButton(onClick = { pages++ }) { Label("Load older messages") } }
                    }
                }
            }
            val reviewing by remember { derivedStateOf { list.firstVisibleItemIndex > 1 } }
            if (reviewing) {
                ExtendedFloatingActionButton(
                    onClick = { scope.launch { list.animateScrollToItem(0) } },
                    Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) { Label(if (view.unread > 0) "Newest (${view.unread} unread)" else "Newest") }
            }
        }
    }
    fun find(key: String?) = shown.messages.find { messageKey(it) == key }
    val reactionRow = rememberReactionRow(model, screen.id, view.canReact)
    held?.let { (key, anchor) ->
        val message = find(key) ?: return@let
        MessageMenu(
            anchor, message.direction == Direction.Outgoing,
            messageActions(
                message, view.canSend,
                onReply = {
                    val author = message.sender
                    if (view.state == GroupState.Active) model.edit(screen.id, composer.text, message.id, author)
                },
                onCopy = { copyText(context, "Message", message.text) },
                onCopyName = { message.attachment?.let { copyText(context, "File name", it.name) } },
                onSave = { files.save(message) },
                onInfo = { info = key },
                onRetry = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                onResend = { resending = message },
                onCancelSending = { files.cancel(message) },
                onDelete = { delete = message },
            ),
            { held = null },
            reactionRow(message) { held = null },
        ) {
            CompositionLocalProvider(LocalMemberNames provides names) {
                BubbleBody(
                    message, false, rememberPhoto(model, screen.id, message),
                    quotedPhoto(model, screen.id, shown.messages, message), {}, null, {},
                    video = rememberVideo(model, screen.id, message),
                )
            }
        }
    }
    find(info)?.let { message ->
        MessageInfoDialog(message, { action, one -> files.copy(message, action, one) }) { info = null }
    }
    files.Windows(
        shown.messages, { if (view.state == GroupState.Active) model.edit(screen.id, composer.text, it.id, it.sender) },
        { info = messageKey(it) }, { delete = it },
    )
    resending?.let { chosen ->
        Confirm(
            "Send this again?",
            "Some members have not confirmed this message. It is sent again only to them, as the same message.",
            "Send again",
            { model.submit(Command.RetryMessage(screen.id, chosen.id)) },
            { resending = null },
        )
    }
    delete?.let { chosen ->
        Confirm(
            "Delete message?", "This deletes only your copy on this device. It is not recalled from anyone.",
            "Delete", { model.submit(Command.ConfirmDelete(screen.id, chosen.id, chosen.order)) }, { delete = null },
        )
    }
}

private enum class GroupAsk { Decline, Cancel, Leave, History, Delete }

/** The setup of a pending group, and the details of one that has a chat. */
@Composable
fun GroupDetailsScreen(model: AppViewModel, id: ConversationId) {
    val view = groupView(model, id)
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    Page(if (view != null && !hasChat(view.state)) "Group" else "Group details", model::back) { modifier ->
        if (view == null) {
            Text("This group is not on this device.", modifier.padding(20.dp))
            return@Page
        }
        var ask by remember { mutableStateOf<GroupAsk?>(null) }
        var name by remember(view.localName) { mutableStateOf(view.localName ?: view.title) }
        val pending = view.state == GroupState.Invited || view.state == GroupState.Waiting
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ConnectionNotice(model)
            Heading(view.title)
            groupStateText(view)?.let { Text(it) }
            if (view.state == GroupState.Invited) {
                val creator = view.members.find { it.isCreator }?.label.orEmpty()
                Text("$creator invites you. Everyone listed must accept before anyone can write.")
            }
            view.expiresAt?.takeIf { pending }?.let {
                Note("The invitation expires ${timeLabel(it, java.time.Instant.now())}.")
            }

            Heading("${view.members.size} people")
            view.members.forEach { member ->
                Column(
                    Modifier.fillMaxWidth().let { row ->
                        val contact = member.contact
                        if (contact == null) row
                        else row.clickable(onClickLabel = "Contact details") { model.navigate(Screen.Contact(contact)) }
                    }.padding(vertical = 4.dp),
                ) {
                    Text(
                        member.label + (if (member.isSelf) " (you)" else "") +
                            (if (member.isCreator) " · creator" else ""),
                    )
                    member.invitedName?.let { Note("The creator calls them “$it”. Not confirmed.") }
                    Note(memberStatus(view, member))
                    if (member.contact == null && !member.isSelf) Note("Fingerprint: ${member.fingerprint}")
                    if (pending && member.requirement == GroupRequirement.NotPaired && !member.isSelf) {
                        TextButton(onClick = { model.navigate(Screen.NewChat) }) { Label("Pair with them") }
                    }
                }
            }

            if (view.state == GroupState.Invited) {
                if (!view.canAccept) Note("Accept becomes available once you are paired with everyone listed.")
                WideButton("Accept", enabled = view.canAccept) { model.submit(Command.AcceptGroup(id)) }
                WideOutlinedButton("Decline") { ask = GroupAsk.Decline }
            }
            if (view.state == GroupState.Waiting) WideOutlinedButton("Cancel this group") { ask = GroupAsk.Cancel }
            if (view.members.any { it.sending }) WideOutlinedButton("Send again") { model.submit(Command.RetryGroup(id)) }

            HorizontalDivider()
            OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Label("Name on this device") }, isError = groupNameProblem(name) != null,
                supportingText = groupNameProblem(name)?.let { problem -> { Text(problem) } },
            )
            WideOutlinedButton(
                "Save name",
                enabled = name.isNotBlank() && name.trim() != view.title && groupNameProblem(name) == null,
            ) { model.submit(Command.RenameGroup(id, name.trim())) }
            if (view.localName != null) {
                TextButton(onClick = { model.submit(Command.RenameGroup(id, null)) }) { Label("Use the original name") }
            }
            SwitchRow("Mute notifications", view.muted) { model.submit(Command.SetGroupMute(id, it)) }
            if (BuildConfig.GROUP_FILES && view.state == GroupState.Active) {
                Heading("Automatic downloads")
                val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
                val own = diagnostics.chatDownloads[id]
                Option("Use the settings for all groups", own == null) { model.submit(Command.SetDownloadLimits(id, null)) }
                Option("Choose for this group", own != null) {
                    if (own == null) model.submit(Command.SetDownloadLimits(id, diagnostics.groupDownloads))
                }
                own?.let { limits ->
                    DownloadChoices(limits, group = true) { model.submit(Command.SetDownloadLimits(id, it)) }
                }
            }
            if (!pending) {
                val others = view.members.mapNotNull { it.contact.takeIf { _ -> !it.isSelf } }
                WideOutlinedButton("New group with these people", enabled = others.isNotEmpty()) {
                    model.navigate(Screen.NewGroup(others.filter { c -> conversations.any { it.contact == c } }))
                }
            }
            if (view.state == GroupState.Active) WideOutlinedButton("Leave group") { ask = GroupAsk.Leave }
            if (hasChat(view.state)) WideOutlinedButton("Delete local history") { ask = GroupAsk.History }
            if (isOver(view.state)) WideOutlinedButton("Delete group") { ask = GroupAsk.Delete }
        }
        val dismiss = { ask = null }
        when (ask) {
            null -> Unit
            GroupAsk.Decline -> Confirm(
                "Decline?", "The group is not created for anyone. The others are told you declined.",
                "Decline", { model.submit(Command.DeclineGroup(id)) }, dismiss,
            )
            GroupAsk.Cancel -> Confirm(
                "Cancel this group?", "The setup ends for everyone who receives the notice.",
                "Cancel group", { model.submit(Command.CancelGroup(id)) }, dismiss, dismiss = "Keep",
            )
            GroupAsk.Leave -> Confirm(
                "Leave this group?",
                "You stop receiving it and cannot rejoin. The others carry on and see that you left. " +
                    "Your history stays on this device.",
                "Leave", { model.submit(Command.LeaveGroup(id)) }, dismiss,
            )
            GroupAsk.History -> Confirm(
                "Delete local history?",
                "This deletes only your copy on this device. You stay " +
                    (if (view.state == GroupState.Active) "in the group." else "out of the group."),
                "Delete", { model.submit(Command.ConfirmDelete(id, null)) }, dismiss,
            )
            GroupAsk.Delete -> Confirm(
                "Delete this group?",
                "It leaves your chat list and its history is deleted from this device. Nobody is told.",
                "Delete", { model.submit(Command.DeleteGroup(id)) { model.home() } }, dismiss,
            )
        }
    }
}

/** Picks people among the contacts. This user is always a member. */
@Composable
fun NewGroupScreen(model: AppViewModel, preselected: List<ContactId>) {
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    var picked by rememberSaveable {
        mutableStateOf(ArrayList(preselected.map { it.value.toString() }))
    }
    var name by rememberSaveable { mutableStateOf("") }
    val request = rememberSaveable { UUID.randomUUID().toString() }
    var busy by remember { mutableStateOf(false) }
    val rows = conversations.sortedBy { it.title.lowercase() }
    val chosen = rows.filter { it.contact.value.toString() in picked && groupIneligibility(it) == null }
    val people = chosen.size + 1
    Page("New group", model::back) { modifier ->
        Column(modifier.padding(horizontal = 20.dp)) {
            OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Label("Group name (optional)") }, isError = groupNameProblem(name) != null,
                supportingText = groupNameProblem(name)?.let { problem -> { Text(problem) } },
            )
            Note("Everyone must be paired with everyone else. Nobody can be added later.")
            LazyColumn(Modifier.weight(1f)) {
                items(rows.size, key = { rows[it].contact.value.toString() }) { index ->
                    val row = rows[index]
                    val id = row.contact.value.toString()
                    val problem = groupIneligibility(row)
                    val on = id in picked && problem == null
                    ListItem(
                        { Text(row.title) },
                        Modifier.toggleable(on, enabled = problem == null, role = Role.Checkbox) { checked ->
                            picked = ArrayList(if (checked) picked + id else picked - id)
                        },
                        supportingContent = problem?.let { text -> { Text(text) } },
                        leadingContent = { Checkbox(on, null, enabled = problem == null) },
                    )
                }
                if (rows.isEmpty()) item { Text("Pair with at least two people first.") }
            }
            Text("$people people including you: " + (listOf("you") + chosen.map { it.title }).joinToString(", "))
            WideButton(
                "Create group",
                enabled = !busy && people in GROUP_MIN_PEOPLE..GROUP_MAX_PEOPLE && groupNameProblem(name) == null,
            ) {
                busy = true
                model.createGroup(UUID.fromString(request), chosen.map { it.contact }, name.trim().ifEmpty { null }) {
                    busy = false
                }
            }
            if (people < GROUP_MIN_PEOPLE) Note("A group needs at least $GROUP_MIN_PEOPLE people.")
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        }
    }
}
