package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.InstantDelivery
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.PictureDraft
import us.voidpoint.arqs.chat.ui.logic.errorText
import us.voidpoint.arqs.chat.ui.logic.httpsOrigin
import us.voidpoint.arqs.chat.ui.logic.nameProblem

const val DEFAULT_SERVER = "https://arqs.voidpoint.us"

@Composable
fun OnboardingScreen(model: AppViewModel, installation: Installation) {
    var name by rememberSaveable { mutableStateOf(installation.displayName.orEmpty()) }
    var server by rememberSaveable { mutableStateOf(installation.serverOrigin ?: DEFAULT_SERVER) }
    var busy by remember { mutableStateOf(false) }
    val origin = httpsOrigin(server)
    var instant by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current.applicationContext
    val notifications = rememberNotificationRequest(openSettingsIfRefused = false)

    fun setUp() {
        busy = true
        if (!notificationsAllowed(context)) notifications()
        model.viewModelScope.launch {
            try {
                val trimmed = name.trim()
                // Recorded before enrollment, so that the next screen does not offer it again.
                InstantDelivery.remember(context, instant)
                // The server is configured first so that enrollment uses it; a failure there stays retryable.
                val configured = model.engine.submit(Command.SetServer(requireNotNull(origin)))
                if (configured is Admission.Rejected) model.report(configured.error)
                val started = model.engine.submit(Command.Initialize(trimmed))
                if (started is Admission.Rejected) model.report(started.error)
                else {
                    model.pictures.saveChosen(context)
                    InstantDelivery.set(context, instant)
                }
            } finally {
                busy = false
            }
        }
    }

    WithPictureEditor(model, PictureDraft.SETUP, name.trim()) { pick -> Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("ARQS Chat", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Private chats with people you add yourself: messages, photos, videos and files" +
                (if (model.engine.groupsAvailable) ", and groups" else "") + ".",
        )
        Text(
            "Everything you send is end-to-end encrypted, so only you and the people in the chat can read it. You need no " +
                "phone number, e-mail address or password. To add someone, you scan a code on each other's phones.",
        )
        Heading("You")
        OutlinedTextField(
            name, { name = it }, Modifier.fillMaxWidth(), label = { Label("Your name (required)") }, singleLine = true,
            supportingText = { Text("Your contacts see it. You can change it later.") },
        )
        model.pictures.chosen?.let { chosen ->
            val shown by produceState<ImageBitmap?>(null, chosen) {
                value = withContext(Dispatchers.Default) {
                    PictureFiles(context).open(chosen.file)?.let { PictureFiles.cut(it, chosen.part) }?.asImageBitmap()
                }
            }
            shown?.let { Image(it, "Your chosen picture", Modifier.size(96.dp).clip(CircleShape)) }
            WideOutlinedButton("Adjust picture") { model.pictures.adjustChosen() }
        }
        WideOutlinedButton(if (model.pictures.chosen == null) "Choose a picture (optional)" else "Choose another picture", onClick = pick)
        Note(PICTURE_NOTE)
        Heading("Server")
        Text(
            "A server passes your messages on and keeps them until the other phone fetches them. It cannot read them. You " +
                "and the people you chat with must use the same one.",
        )
        OutlinedTextField(
            server, { server = it }, Modifier.fillMaxWidth(), label = { Label("Server address") }, singleLine = true,
            isError = origin == null,
            supportingText = { Text(serverHint(origin)) },
        )
        ConnectionTest(origin)
        SetupDelivery(instant) { instant = it }
        ConnectionNotice(model, details = true)
        installation.error?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
        if (installation.identity == IdentityStatus.TemporarilyUnavailable) {
            Text("Your existing identity is temporarily unavailable. Try again.", color = MaterialTheme.colorScheme.error)
        }
        if (busy || installation.enrollment == EnrollmentStatus.Pending) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        WideButton("Confirm setup", enabled = !busy && nameProblem(name) == null && origin != null, onClick = ::setUp)
        nameProblem(name)?.let { Note(it) }
    } }
}

internal fun serverHint(origin: String?) = when (origin) {
    null -> "Enter an address that starts with https://"
    DEFAULT_SERVER ->
        "This is the public test server run by the developer of ARQS Chat. Leave it as it is, unless someone gave you " +
            "another address."
    else -> "Everyone you want to chat with has to use this server too."
}

@Composable
fun IdentityLostScreen(model: AppViewModel) {
    var confirm by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Identity lost", style = MaterialTheme.typography.headlineMedium)
        Text("This device can no longer use its identity key. Resetting creates a new identity.")
        WideButton("Reset identity") { confirm = true }
    }
    if (confirm) {
        Confirm(
            "Reset identity?",
            "Your contacts will not recognize the new identity and you must pair again. History is not transferred.",
            "Reset", { model.submit(Command.ConfirmReset) }, { confirm = false },
        )
    }
}
