package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.Command
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.isSize
import us.voidpoint.arqs.chat.ui.logic.sizeBytes
import us.voidpoint.arqs.chat.ui.logic.sizeParts

/** What downloads by itself, on Wi-Fi and on mobile data: in all chats or groups, or in one of them. */
@Composable
fun DownloadsScreen(model: AppViewModel, screen: Screen.Downloads) {
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val common = if (screen.group) diagnostics.groupDownloads else diagnostics.downloads
    val limits = if (screen.id == null) common else diagnostics.chatDownloads[screen.id]
    fun amount(value: Long?) = value?.takeIf(::isSize)?.let { sizeParts(it).first }.orEmpty()
    var wifi by rememberSaveable(limits?.wifi) { mutableStateOf(amount(limits?.wifi)) }
    var mobile by rememberSaveable(limits?.mobile) { mutableStateOf(amount(limits?.mobile)) }
    fun set(next: DownloadLimits?) = model.submit(Command.SetDownloadLimits(screen.id, next, groups = screen.id == null && screen.group))
    fun unsaved(value: Long?, typed: String) = value != null && isSize(value) && sizeBytes(typed, sizeParts(value).second) == null
    val leave = rememberLeave(model, unsaved(limits?.wifi, wifi) || unsaved(limits?.mobile, mobile)) {
        wifi = amount(limits?.wifi)
        mobile = amount(limits?.mobile)
    }
    SettingsPage(if (screen.id == null && screen.group) "Automatic downloads in groups" else "Automatic downloads", leave) {
        if (screen.id != null) Tiles {
            row { ChoiceTile(if (screen.group) "Same as all groups" else "Same as all chats", limits == null) { set(null) } }
            row { ChoiceTile(if (screen.group) "Choose for this group" else "Choose for this chat", limits != null) { if (limits == null) set(common) } }
        }
        if (limits != null) {
            DownloadChoice(
                "On Wi-Fi", "Never", limits.wifi, if (screen.group) DownloadLimits.DEFAULT_GROUP else DownloadLimits.DEFAULT_WIFI,
                wifi, { wifi = it },
            ) { set(limits.copy(wifi = it)) }
            DownloadChoice(
                "On mobile data", "Don't download files", limits.mobile,
                if (screen.group) DownloadLimits.DEFAULT_GROUP else DownloadLimits.DEFAULT_MOBILE, mobile, { mobile = it },
            ) { set(limits.copy(mobile = it)) }
            Note(
                "A metered Wi-Fi network, such as a phone hotspot, counts as mobile data, by Android's own setting. " +
                    "A file that would use more than 10% of the free space always asks first." + if (screen.group) "" else
                    " Small files and photos that arrive in one piece are received with the message and cannot be held back.",
            )
        }
    }
}

@Composable
private fun DownloadChoice(
    title: String, never: String, value: Long, default: Long, amount: String, onAmount: (String) -> Unit, onChange: (Long) -> Unit,
) = Tiles(title) {
    val sized = isSize(value)
    row { ChoiceTile(never, value == DownloadLimits.NEVER) { onChange(DownloadLimits.NEVER) } }
    row { ChoiceTile("Up to a size", sized) { if (!sized) onChange(default) } }
    if (sized) row {
        val gigabytes = sizeParts(value).second
        ContentRow {
            SettingsField(
                "Size", amount, if (sizeBytes(amount, gigabytes) == null) "Enter a size. The last one still applies." else null,
                KeyboardType.Decimal,
            ) {
                onAmount(it)
                sizeBytes(it, gigabytes)?.let(onChange)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SizeUnit("MB", !gigabytes) { sizeBytes(amount, false)?.let(onChange) }
                SizeUnit("GB", gigabytes) { sizeBytes(amount, true)?.let(onChange) }
            }
        }
    }
    row { ChoiceTile("No limit", value == DownloadLimits.NO_LIMIT) { onChange(DownloadLimits.NO_LIMIT) } }
}

@Composable
private fun SizeUnit(label: String, chosen: Boolean, onChoose: () -> Unit) {
    Row(
        Modifier.heightIn(min = 48.dp).selectable(chosen, role = Role.RadioButton, onClick = onChoose).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(chosen, null, Modifier.width(40.dp))
        Text(label)
    }
}
