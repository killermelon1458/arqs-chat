package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.TransferLog
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*
import us.voidpoint.arqs.chat.updates.Repository
import us.voidpoint.arqs.chat.updates.Updates

/** The first page: only rows, each with its present state, that open a page of their own. */
@Composable
fun SettingsScreen(model: AppViewModel) {
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val preferences by model.engine.preferences.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val updates by remember(context) { Updates.of(context) }.state.collectAsStateWithLifecycle()
    val allowed by rememberOnResume(::notificationsAllowed)
    fun open(section: Section) = model.navigate(Screen.SettingsOf(section))
    val urgent = attention(installation, diagnostics, allowed)
    SettingsPage("Settings", model::back) {
        if (urgent.isNotEmpty()) Tiles("Needs your attention", urgent = true) {
            urgent.forEach { row { NavRow(it.title, it.text, icon = Icons.Outlined.WarningAmber) { open(it.opens) } } }
        }
        val name = installation.displayName.orEmpty()
        Tiles {
            row {
                NavRow(
                    name.ifEmpty { "Profile" },
                    if (installation.avatarAwaitingConsent) "Your picture has not been shared yet" else "Your name and picture",
                    leading = { Avatar(installation.avatar, name, 56) },
                ) { open(Section.Profile) }
            }
        }
        Tiles("General") {
            row {
                NavRow(
                    "Appearance", "${preferences.appearance.name} · ${palette(preferences.accent)?.name ?: "Match my phone"}",
                    icon = Icons.Outlined.Palette,
                ) { open(Section.Appearance) }
            }
            row {
                NavRow(
                    "Notifications",
                    if (!allowed) "Off" else if (preferences.notificationPreviews) "Names and messages shown" else "Names and messages hidden",
                    icon = Icons.Outlined.Notifications,
                ) { open(Section.Notifications) }
            }
            row {
                NavRow("Privacy", privacyText(preferences, diagnostics.held), icon = Icons.Outlined.Lock) { open(Section.Privacy) }
            }
            row {
                NavRow("Files and playback", limitsText(diagnostics.downloads), icon = Icons.Outlined.FolderOpen) { open(Section.Files) }
            }
        }
        Tiles("Connection and app") {
            row {
                NavRow(
                    "Server and connection", serverText(installation, diagnostics), icon = Icons.Outlined.Dns,
                ) { open(Section.Server) }
            }
            row { NavRow("Updates", updateSummary(updates), icon = Icons.Outlined.SystemUpdate) { open(Section.Updates) } }
            row { NavRow("Diagnostics", problemsText(diagnostics), icon = Icons.Outlined.MonitorHeart) { open(Section.Diagnostics) } }
            row { NavRow("About", "Version ${BuildConfig.VERSION_NAME}", icon = Icons.Outlined.Info) { open(Section.About) } }
        }
    }
}

@Composable
fun SettingsSection(model: AppViewModel, section: Section) {
    val preferences by model.engine.preferences.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun update(next: Preferences) = model.submit(Command.UpdatePreferences(next))
    when (section) {
        Section.Profile -> ProfilePage(model)
        Section.Appearance -> SettingsPage("Appearance", model::back) {
            Tiles("Light or dark") {
                Appearance.entries.forEach { choice ->
                    row { ChoiceTile(choice.name, preferences.appearance == choice) { update(preferences.copy(appearance = choice)) } }
                }
            }
            Tiles("Color theme") {
                themeChoices().forEach { (label, saved) ->
                    val shown = PALETTES.find { it.id == saved }
                    row {
                        ChoiceTile(label, palette(preferences.accent)?.id == saved, trailing = shown?.let { { Swatch(it) } }) {
                            update(preferences.copy(accent = saved))
                        }
                    }
                }
            }
        }
        Section.Notifications -> SettingsPage("Notifications", model::back) {
            NotificationSettings(preferences.notificationPreviews) { update(preferences.copy(notificationPreviews = it)) }
        }
        Section.Privacy -> SettingsPage("Privacy", model::back) {
            Tiles(note = "Delivery receipts are always sent.") {
                row {
                    SwitchTile("Send read receipts", preferences.sendReadReceipts, icon = Icons.Outlined.DoneAll) {
                        update(preferences.copy(sendReadReceipts = it))
                    }
                }
            }
            if (diagnostics.held.isEmpty()) Tiles("Blocked and removed") { row { InfoRow("Nobody is blocked", icon = Icons.Outlined.Block) } }
            else Tiles("Blocked and removed", "Unblocking does not restore trust or a connection. Pair again to talk.") {
                diagnostics.held.forEach { held -> row { Held(model, held) } }
            }
        }
        Section.Files -> SettingsPage("Files and playback", model::back) {
            Tiles("Automatic downloads") {
                row {
                    NavRow("In chats", limitsText(diagnostics.downloads), icon = Icons.Outlined.Person) {
                        model.navigate(Screen.Downloads(null, false))
                    }
                }
                if (BuildConfig.GROUP_FILES) row {
                    NavRow("In groups", limitsText(diagnostics.groupDownloads), icon = Icons.Outlined.Group) {
                        model.navigate(Screen.Downloads(null, true))
                    }
                }
            }
            model.large?.let { large ->
                val total by large.total.collectAsStateWithLifecycle()
                LaunchedEffect(large) { withContext(Dispatchers.IO) { large.count() } }
                PreparedPictures(total, large::freeAll)
            }
            val playback = remember(context) { Playback.of(context) }
            Tiles(
                "Playback",
                "Off: video and audio pause when you leave the player. On: they go on, with controls in the " +
                    "notification and on the lock screen. Names show there only if notifications may show sender " +
                    "and message.",
            ) {
                row {
                    SwitchTile("Keep playing in the background", playback.background, icon = Icons.Outlined.PlayCircle) {
                        playback.keepInBackground(it)
                    }
                }
            }
        }
        Section.Server -> ServerPage(model)
        Section.Limits -> AdvancedLimits(model, diagnostics.limits)
        Section.Updates -> SettingsPage("Updates", model::back) {
            val updates = remember(context) { Updates.of(context) }
            val found by updates.state.collectAsStateWithLifecycle()
            UpdateSettings(
                found, { Updates.checkNow(updates) }, { release -> openRelease(context, release) { model.message = it } },
                updates::setAutomatic, updates::setWanted,
            )
        }
        Section.Diagnostics -> SettingsPage("Diagnostics", model::back) { DiagnosticsRows(model, diagnostics) }
        Section.About -> SettingsPage("About", model::back) {
            Tiles {
                row { InfoRow("ARQS Chat version ${BuildConfig.VERSION_NAME}", "Commit ${BuildConfig.COMMIT}", icon = Icons.Outlined.Info) }
                row {
                    NavRow("Source code", Repository.HOME.removePrefix("https://"), icon = Icons.Outlined.Code, opens = "Open in the browser") {
                        openPage(context, Repository.HOME) { model.message = "No browser was found. The source code is at $it" }
                    }
                }
                row {
                    NavRow("License", "GPL-3.0-only", icon = Icons.Outlined.Gavel) { model.navigate(Screen.SettingsOf(Section.License)) }
                }
                row {
                    NavRow("Third-party notices", "The libraries in this app", icon = Icons.AutoMirrored.Outlined.Article) {
                        model.navigate(Screen.SettingsOf(Section.Notices))
                    }
                }
            }
        }
        Section.License -> LegalPage("License", "LICENSE", model::back)
        Section.Notices -> LegalPage("Third-party notices", "THIRD-PARTY-NOTICES.txt", model::back)
    }
}

/** The two main colors of a theme. Its name says which one it is. */
@Composable
private fun Swatch(palette: Palette) {
    Box(Modifier.size(32.dp).background(palette.accent, CircleShape), contentAlignment = Alignment.Center) {
        Box(Modifier.size(18.dp).background(palette.base, CircleShape))
    }
}

@Composable
internal fun PreparedPictures(bytes: Long, onFree: () -> Unit) = Tiles(
    "Very large pictures",
    "After View picture, a very large picture opens at once because parts of it are kept ready. Freeing this storage deletes no picture.",
) {
    row {
        InfoRow(
            "Storage used", if (bytes > 0) formatSize(bytes) else "None", icon = Icons.Outlined.Image,
            action = if (bytes > 0) ({ TextButton(onFree) { Label("Free up ${formatSize(bytes)}") } }) else null,
        )
    }
}

@Composable
private fun Held(model: AppViewModel, held: HeldContact) = InfoRow(
    held.label, held.fingerprint.chunked(4).joinToString(" "),
    if (held.cleanupPending) "Removing its server link or saved keys is not finished." else null, leading = { Initials(held.label) },
) {
    FlowRow {
        if (held.blocked) TextButton({ model.submit(Command.SetBlocked(held.id, false)) }) { Label("Unblock") }
        if (held.cleanupPending) TextButton({ model.submit(Command.RetryCleanup(held.id)) }) { Label("Retry cleanup") }
    }
}

@Composable
private fun ProfilePage(model: AppViewModel) {
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    WithPictureEditor(model, PictureDraft.OWN, installation.displayName.orEmpty()) { pick -> Profile(model, installation, pick) }
}

@Composable
private fun Profile(model: AppViewModel, installation: Installation, pick: () -> Unit) {
    val context = LocalContext.current
    val saved = installation.displayName.orEmpty()
    var name by rememberSaveable(saved) { mutableStateOf(saved) }
    var share by rememberSaveable { mutableStateOf(false) }
    SettingsPage("Profile", rememberLeave(model, name.trim() != saved) { name = saved }) {
        BigAvatar(installation.avatar, saved)
        Tiles("Name", "Your name is shared with contacts.") {
            row {
                ContentRow {
                    SettingsField("Display name", name, nameProblem(name)) { name = it }
                    WideOutlinedButton("Save name", enabled = name.trim() != saved && nameProblem(name) == null) {
                        model.submit(Command.SetOwnName(name.trim()))
                    }
                }
            }
        }
        Tiles("Picture", PICTURE_NOTE) {
            if (installation.avatarAwaitingConsent) row {
                ActionRow("Share picture with contacts", "This picture has not been shared yet.", icon = Icons.Outlined.Share) { share = true }
            }
            installation.avatar?.let { ref ->
                row { ActionRow("Adjust picture", icon = Icons.Outlined.Crop) { model.pictures.adjust(context, ref, PictureDraft.OWN) } }
            }
            row { ActionRow(if (installation.avatar == null) "Choose picture" else "Choose another picture", icon = Icons.Outlined.PhotoCamera, onClick = pick) }
            if (installation.avatar != null) row {
                ActionRow("Remove picture", icon = Icons.Outlined.HideImage) { model.submit(Command.SetOwnAvatar(null)) }
            }
        }
        Tiles("Identity") { row { Fingerprint("Your identity fingerprint", installation.fingerprint) } }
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

const val PICTURE_NOTE = "Your contacts get only the part in the circle. Photo details such as location are removed before it is sent."

@Composable
fun BigAvatar(ref: AvatarRef?, name: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Avatar(ref, name, 96) }
}

@Composable
fun Fingerprint(title: String, value: String?) {
    val context = LocalContext.current
    InfoRow(title, value ?: "Unavailable", icon = Icons.Outlined.Fingerprint, action = value?.let { {
        TextButton({ copyText(context, "Fingerprint", it) }, Modifier.heightIn(min = 48.dp)) { Label("Copy fingerprint") }
    } })
}

@Composable
private fun ServerPage(model: AppViewModel) {
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val saved = installation.serverOrigin ?: DEFAULT_SERVER
    var server by rememberSaveable(saved) { mutableStateOf(saved) }
    var switchTo by rememberSaveable { mutableStateOf<String?>(null) }
    val origin = httpsOrigin(server)
    SettingsPage("Server and connection", rememberLeave(model, server.trim() != saved) { server = saved }) {
        if (installation.serverKeyLost) Tiles(urgent = true) {
            row {
                InfoRow(
                    "The saved server key is lost, so this phone cannot use its server account any more.",
                    "Connecting again makes a new one. Your identity and chats stay; use Fix link with " +
                        "each contact to talk again. Links of the old account may remain on the server.",
                    icon = Icons.Outlined.WarningAmber,
                )
            }
            row { ActionRow("Connect again", icon = Icons.Outlined.Refresh) { model.submit(Command.ConnectAgain) } }
        }
        Tiles("Server") {
            row {
                InfoRow(
                    "Status: " + enrollmentText(installation.enrollment), diagnostics.connection?.let(::connectionText), icon = Icons.Outlined.Dns,
                )
            }
            if (installation.enrollment != EnrollmentStatus.Active) row {
                ActionRow("Retry enrollment", icon = Icons.Outlined.Refresh) { model.submit(Command.RetryEnrollment) }
            }
            row {
                ContentRow {
                    SettingsField("Server address", server, if (origin == null) "Enter an address such as $DEFAULT_SERVER" else null) { server = it }
                    WideOutlinedButton("Change server", enabled = origin != null && origin != installation.serverOrigin) { switchTo = origin }
                }
            }
        }
        Tiles("Connection") {
            row {
                ContentRow {
                    ConnectionTest(
                        origin, model.engine::checkOwnConnection.takeIf { origin == installation.serverOrigin },
                        problem = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Tiles {
            row {
                NavRow("Advanced limits", serverLimitsText(diagnostics.limits), icon = Icons.Outlined.Speed) {
                    model.navigate(Screen.SettingsOf(Section.Limits))
                }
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
}

@Composable
private fun DiagnosticsRows(model: AppViewModel, diagnostics: Diagnostics) {
    val context = LocalContext.current
    if (diagnostics.lostMessages > 0) Tiles(urgent = true) {
        row {
            InfoRow(
                "Received data lost before it could be read: " + diagnostics.lostMessages,
                "Ask your contacts to send again if something is missing.", icon = Icons.Outlined.WarningAmber,
            ) {
                val colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
                TextButton({ model.submit(Command.AcknowledgeLostMessages(diagnostics.lossMark)) }, colors = colors) { Label("Dismiss loss record") }
            }
        }
    }
    Tiles("Now", "A reachable server does not mean a contact is online.") {
        row {
            InfoRow(
                "Server connection: " + enrollmentText(diagnostics.enrollment), diagnostics.connection?.let(::connectionText),
                icon = Icons.Outlined.Dns,
                action = diagnostics.connectionDetails?.let { details -> {
                    TextButton({ copyText(context, "Connection details", connectionDetailsReport(details)) }) { Label("Copy connection details") }
                } },
            )
        }
        diagnostics.problem?.let { row { InfoRow(problemText(it), icon = Icons.Outlined.WarningAmber) } }
        if (diagnostics.waitingMessages > 0) row {
            InfoRow("Received data waiting for a pairing to finish: " + diagnostics.waitingMessages, icon = Icons.Outlined.HourglassEmpty)
        }
        diagnostics.unreadablePairings.map(::unreadableText).distinct().forEach { row { InfoRow(it, icon = Icons.Outlined.WarningAmber) } }
    }
    Tiles("Earlier") {
        row { InfoRow("Last successful send: " + timeText(diagnostics.lastSentAt), icon = Icons.Outlined.Upload) }
        row { InfoRow("Last successful receive: " + timeText(diagnostics.lastReceivedAt), icon = Icons.Outlined.Download) }
        diagnostics.lastProblem?.let {
            row { InfoRow("Last error: " + problemText(it) + " (" + timeText(it.at) + ")", icon = Icons.Outlined.History) }
        }
        TransferLog.lines(context).lastOrNull()?.let { row { InfoRow("Last transfer stall: $it", icon = Icons.Outlined.History) } }
        diagnostics.error?.let {
            row { InfoRow("Last problem: " + errorText(it) + " (" + it.code.name + ")", icon = Icons.Outlined.History) }
        }
        if (diagnostics.linksLeftBehind > 0) row { InfoRow(linksLeftText(diagnostics.linksLeftBehind), icon = Icons.Outlined.LinkOff) }
        if (diagnostics.setAsidePairings > 0) row { InfoRow(setAsideText(diagnostics.setAsidePairings), icon = Icons.Outlined.Inventory2) }
    }
    Tiles {
        row {
            ActionRow("Copy diagnostics", "Names no identity, contact or message", icon = Icons.Outlined.ContentCopy) {
                copyText(
                    context, "Diagnostics",
                    diagnosticsReport(diagnostics, BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, TransferLog.lines(context) + TransferLog.steps(context)),
                )
            }
        }
    }
}

/** A text of the repository that is part of the app, without its fixed line breaks. */
@Composable
private fun LegalPage(title: String, file: String, onBack: () -> Unit) {
    val context: Context = LocalContext.current
    val parts by produceState(emptyList<String>(), file) {
        value = withContext(Dispatchers.IO) { paragraphs(context.assets.open(file).use { it.readBytes().decodeToString() }) }
    }
    Page(title, onBack) { modifier ->
        Box(modifier, contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = 640.dp).fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { items(parts) { Text(it, style = MaterialTheme.typography.bodySmall) } }
        }
    }
}
