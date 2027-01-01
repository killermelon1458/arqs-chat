package us.voidpoint.arqs.chat.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import us.voidpoint.arqs.chat.ui.logic.timeText
import us.voidpoint.arqs.chat.updates.Release
import us.voidpoint.arqs.chat.updates.Repository
import us.voidpoint.arqs.chat.updates.UpdateKind
import us.voidpoint.arqs.chat.updates.UpdateProblem
import us.voidpoint.arqs.chat.updates.UpdateState

internal const val MAJOR_TEXT =
    "This is a major change: the new version and older ones may not work together, so your contacts may have to " +
        "update too before you can talk."

internal fun kindText(kind: UpdateKind) = when (kind) {
    UpdateKind.Security -> "Security fixes"
    UpdateKind.Fixes -> "Bug fixes"
    UpdateKind.Features -> "New features"
    UpdateKind.Major -> "Major changes"
}

internal fun kindsText(kinds: Set<UpdateKind>) = UpdateKind.entries.filter { it in kinds }.joinToString(", ", transform = ::kindText)

/** What the last check found, in words. */
internal fun updateText(state: UpdateState): String = when {
    state.checkedAtMs == 0L -> "Not checked yet."
    !state.anyRelease -> "No release has been published yet."
    state.newer.isEmpty() -> "You have the newest version."
    else -> "Version ${state.newer.first().version} is available."
}

internal fun updateProblemText(problem: UpdateProblem) = when (problem) {
    UpdateProblem.NoConnection -> "GitHub could not be reached. Check your internet connection and try again."
    UpdateProblem.Limited -> "GitHub allows only a limited number of checks from one connection. Try again in an hour."
    UpdateProblem.Unreadable -> "GitHub gave an unexpected answer. Try again later."
}

/** Opens the page of that release in the browser. The address is built here, never taken from an answer. */
internal fun openRelease(context: Context, release: Release, onProblem: (String) -> Unit) =
    openPage(context, Repository.page(release.version)) { onProblem("No browser was found. The new version is at $it") }

internal fun openPage(context: Context, page: String, onNoBrowser: (String) -> Unit) {
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(page)).addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (_: ActivityNotFoundException) {
        onNoBrowser(page)
    }
}

/** On the chat list, about something the user wants to be told about. */
@Composable
fun UpdateNotice(state: UpdateState, onUpdate: (Release) -> Unit, onNotNow: () -> Unit) {
    val release = state.notice ?: return
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text("ARQS Chat ${release.version} is available: ${kindsText(state.kinds)}.")
            if (UpdateKind.Major in state.kinds) Text(MAJOR_TEXT)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onTertiaryContainer)
                TextButton({ onUpdate(release) }, colors = colors) { Label("Update") }
                TextButton(onNotNow, colors = colors) { Label("Not now") }
            }
        }
    }
}

/** The page in Settings. */
@Composable
fun UpdateSettings(
    state: UpdateState, onCheck: () -> Unit, onUpdate: (Release) -> Unit,
    onAutomatic: (Boolean) -> Unit, onWanted: (UpdateKind, Boolean) -> Unit,
) {
    Tiles {
        row {
            InfoRow(
                updateText(state), if (state.checkedAtMs == 0L) null else "Last check: " + timeText(Instant.ofEpochMilli(state.checkedAtMs)),
                icon = Icons.Outlined.SystemUpdate,
            )
        }
        state.newer.firstOrNull()?.let { newest ->
            row {
                ContentRow {
                    // Every one, whatever the switches say.
                    state.newer.take(SHOWN).forEach { Text("${it.version}: ${kindsText(it.kinds)}") }
                    if (state.newer.size > SHOWN) Text("And ${state.newer.size - SHOWN} older ones: ${kindsText(state.kinds)} in all.")
                    if (UpdateKind.Major in state.kinds) Text(MAJOR_TEXT)
                    WideButton("Update") { onUpdate(newest) }
                }
            }
        }
        row {
            Column {
                ActionRow("Check for updates", icon = Icons.Outlined.Refresh, enabled = !state.checking, onClick = onCheck)
                if (state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        state.problem?.let { problem ->
            row {
                InfoRow(
                    updateProblemText(problem), "Tried: " + timeText(Instant.ofEpochMilli(state.problemAtMs)), icon = Icons.Outlined.WarningAmber,
                )
            }
        }
    }
    Tiles(
        note = "At most once a day. A check asks GitHub, where the app is published, for the list of versions. GitHub sees " +
            "your internet address, as any website does, but nothing about you or your chats.",
    ) { row { SwitchTile("Check when the app opens", state.automatic, icon = Icons.Outlined.Schedule, onChange = onAutomatic) } }
    Tiles("Tell me about") {
        UpdateKind.entries.forEach { kind ->
            row {
                SwitchTile(
                    kindText(kind), kind in state.wanted,
                    if (kind == UpdateKind.Major) "The new version and older ones may not work together." else null, enabled = state.automatic,
                ) { onWanted(kind, it) }
            }
        }
    }
}

/** For the row in Settings. */
internal fun updateSummary(state: UpdateState): String = when {
    state.checking -> "Checking"
    state.newer.isNotEmpty() -> "Version ${state.newer.first().version} is available"
    state.problem != null -> "The last check failed"
    state.checkedAtMs == 0L -> "Not checked yet"
    !state.anyRelease -> "No release yet"
    else -> "Up to date"
}

private const val SHOWN = 10
