package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.ui.logic.sizeBytes
import us.voidpoint.arqs.chat.ui.logic.sizeParts

/** The two choices of what downloads by itself, on Wi-Fi and on mobile data. */
@Composable
fun DownloadChoices(limits: DownloadLimits, group: Boolean = false, onChange: (DownloadLimits) -> Unit) {
    DownloadChoice(
        "On Wi-Fi", "Never", limits.wifi, if (group) DownloadLimits.DEFAULT_GROUP else DownloadLimits.DEFAULT_WIFI,
    ) { onChange(limits.copy(wifi = it)) }
    DownloadChoice(
        "On mobile data", "Don't download files", limits.mobile,
        if (group) DownloadLimits.DEFAULT_GROUP else DownloadLimits.DEFAULT_MOBILE,
    ) { onChange(limits.copy(mobile = it)) }
    Text(
        "A metered Wi-Fi network, such as a phone hotspot, counts as mobile data, by Android's own setting. " +
            "A file that would use more than 10% of the free space always asks first." + if (group) "" else
            " Small files and photos that arrive in one piece are received with the message and cannot be held back.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun DownloadChoice(title: String, never: String, value: Long, default: Long, onChange: (Long) -> Unit) {
    val sized = value != DownloadLimits.NEVER && value != DownloadLimits.NO_LIMIT
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Option(never, value == DownloadLimits.NEVER) { onChange(DownloadLimits.NEVER) }
        Option("Up to a size", sized) { if (!sized) onChange(default) }
        if (sized) {
            val stored = sizeParts(value)
            var amount by rememberSaveable(title, value) { mutableStateOf(stored.first) }
            val gigabytes = stored.second
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    amount, {
                        amount = it
                        sizeBytes(it, gigabytes)?.let(onChange)
                    },
                    Modifier.width(120.dp), singleLine = true, label = { Text("Size") },
                )
                Option("MB", !gigabytes, fill = false) { sizeBytes(amount, false)?.let(onChange) }
                Option("GB", gigabytes, fill = false) { sizeBytes(amount, true)?.let(onChange) }
            }
        }
        Option("No limit", value == DownloadLimits.NO_LIMIT) { onChange(DownloadLimits.NO_LIMIT) }
    }
}

@Composable
fun Option(label: String, chosen: Boolean, fill: Boolean = true, onChoose: () -> Unit) {
    Row(
        (if (fill) Modifier.fillMaxWidth() else Modifier).selectable(chosen, role = Role.RadioButton, onClick = onChoose),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(chosen, null, Modifier.width(40.dp))
        Text(label)
    }
}
