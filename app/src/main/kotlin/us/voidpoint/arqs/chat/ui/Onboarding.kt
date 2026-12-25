package us.voidpoint.arqs.chat.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.errorText
import us.voidpoint.arqs.chat.ui.logic.httpsOrigin
import us.voidpoint.arqs.chat.ui.logic.nameProblem

const val DEFAULT_SERVER = "https://arqs.voidpoint.us"

@Composable
fun OnboardingScreen(model: AppViewModel, installation: Installation) {
    var name by rememberSaveable { mutableStateOf(installation.displayName.orEmpty()) }
    var server by rememberSaveable { mutableStateOf(installation.serverOrigin ?: DEFAULT_SERVER) }
    var picture by remember { mutableStateOf<Pair<AvatarInput, Bitmap>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val pick = rememberPicturePicker({ input, preview -> picture = input to preview }, { model.message = it })
    val origin = httpsOrigin(server)

    fun setUp() {
        busy = true
        model.viewModelScope.launch {
            try {
                val trimmed = name.trim()
                // The server is configured first so that enrollment uses it; a failure there stays retryable.
                val configured = model.engine.submit(Command.SetServer(requireNotNull(origin)))
                if (configured is Admission.Rejected) model.report(configured.error)
                val started = model.engine.submit(Command.Initialize(trimmed))
                if (started is Admission.Rejected) model.report(started.error)
                else picture?.let { model.engine.submit(Command.SetOwnAvatar(it.first)) }
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("ARQS Chat", style = MaterialTheme.typography.headlineMedium)
        Text("Encrypted one-to-one chat with people you pair with yourself.")
        OutlinedTextField(
            name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Display name (required)") }, singleLine = true,
        )
        picture?.let { (_, preview) ->
            val bitmap = remember(preview) { preview.asImageBitmap() }
            Image(bitmap, "Your chosen picture", Modifier.size(96.dp), contentScale = ContentScale.Crop)
        }
        WideOutlinedButton("Choose a picture (optional)", onClick = pick)
        Note("The picture stays on this device and is not shared.")
        OutlinedTextField(
            server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Server address") }, singleLine = true,
            isError = origin == null,
            supportingText = { Text(if (origin == null) "Enter an https:// address." else "Public test server by default.") },
        )
        BackgroundExplanation()
        ConnectionNotice(model)
        installation.error?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
        if (installation.identity == IdentityStatus.TemporarilyUnavailable) {
            Text("Your existing identity is temporarily unavailable. Try again.", color = MaterialTheme.colorScheme.error)
        }
        if (busy || installation.enrollment == EnrollmentStatus.Pending) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        WideButton("Confirm setup", enabled = !busy && nameProblem(name) == null && origin != null, onClick = ::setUp)
        nameProblem(name)?.let { Note(it) }
    }
}

@Composable
fun BackgroundExplanation() {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    Note(
        "Messages are fetched in the background on a best-effort basis. Android may delay them and their " +
            "notifications. Allow notifications to be told about new messages.",
    )
    if (Build.VERSION.SDK_INT >= 33) {
        WideOutlinedButton("Allow notifications") { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    TextButton(onClick = { openNotificationSettings(context) }) { Text("Notification settings") }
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
