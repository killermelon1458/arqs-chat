package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import us.voidpoint.arqs.chat.contract.Command
import us.voidpoint.arqs.chat.contract.LimitSettings

/** The server limits a user may state by hand. Blank means the default. */
@Composable
fun AdvancedLimits(model: AppViewModel, limits: LimitSettings) {
    var packet by rememberSaveable(limits.packetKib) { mutableStateOf(limits.packetKib?.toString().orEmpty()) }
    var sends by rememberSaveable(limits.sendsPerMinute) { mutableStateOf(limits.sendsPerMinute?.toString().orEmpty()) }
    val packetValue = packet.toIntOrNull()
    val sendsValue = sends.toIntOrNull()
    val packetOk = packet.isEmpty() || packetValue in 16..16_384
    val sendsOk = sends.isEmpty() || sendsValue in 10..100_000
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)

    Note("Only for a server you know allows more. A value that is too high slows transfers down or is refused.")
    OutlinedTextField(
        packet, { packet = it }, Modifier.fillMaxWidth(), singleLine = true, isError = !packetOk,
        label = { Label("Packet size in KiB (default 256)") }, keyboardOptions = numbers,
    )
    OutlinedTextField(
        sends, { sends = it }, Modifier.fillMaxWidth(), singleLine = true, isError = !sendsOk,
        label = { Label("Sends per minute (default 600)") }, keyboardOptions = numbers,
    )
    limits.refusedPacketKib?.let { Text(refusedPacketText(it), color = MaterialTheme.colorScheme.error) }
    WideOutlinedButton("Save limits", enabled = packetOk && sendsOk) {
        model.submit(Command.SetLimits(packetValue, sendsValue)) { model.message = "Saved." }
    }
    WideOutlinedButton("Reset to default", enabled = limits.packetKib != null || limits.sendsPerMinute != null) {
        packet = ""
        sends = ""
        model.submit(Command.SetLimits(null, null)) { model.message = "Saved." }
    }
}

fun refusedPacketText(kib: Int): String =
    "The server refused packets of $kib KiB, so 256 KiB is used and files are being sent again. " +
        "Check Settings > Advanced > Packet size."
