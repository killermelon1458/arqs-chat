package us.voidpoint.arqs.chat.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.core.connect.CheckResult
import us.voidpoint.arqs.chat.core.connect.ConnectionCheck
import us.voidpoint.arqs.chat.core.connect.connectionReport

/** Tries [origin] step by step. It sends no key, and what can be copied names no identity or contact. */
@Composable
fun ConnectionTest(origin: String?) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val versions = remember { ConnectionCheck().versions }
    var results by remember(origin) { mutableStateOf(emptyList<CheckResult>()) }
    var running by remember(origin) { mutableStateOf<Job?>(null) }
    var outcome by remember(origin) { mutableStateOf<String?>(null) }
    DisposableEffect(origin) { onDispose { running?.cancel() } }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        WideOutlinedButton(if (running == null) "Test connection" else "Cancel test", enabled = origin != null) {
            val current = running
            if (current != null) {
                current.cancel()
                running = null
                outcome = "Test cancelled."
            } else if (origin != null) {
                results = emptyList()
                outcome = null
                running = scope.launch {
                    val check = ConnectionCheck(verifier = HttpsURLConnection.getDefaultHostnameVerifier())
                    val finished = withTimeoutOrNull(45_000) { check.run(origin) { results = results + it } }
                    if (finished == null) outcome = "The test took too long and was stopped."
                    running = null
                }
            }
        }
        Note("TLS versions this phone supports: " + versions.joinToString().ifEmpty { "none usable" })
        if (running != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        results.forEach {
            Text(
                (if (it.passed) "✓ " else "✗ ") + it.step.label + ": " + it.note,
                color = if (it.passed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
        }
        outcome?.let { Text(it) }
        if (running == null && results.isNotEmpty() && origin != null) {
            TextButton(onClick = {
                copyText(
                    context, "Connection test",
                    connectionReport(BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, origin, versions, results),
                )
            }) { Label("Copy results") }
        }
    }
}

/** What can be copied about a connection failure that has no known cause. */
fun connectionDetailsReport(details: String): String =
    "ARQS Chat ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}\n$details"
