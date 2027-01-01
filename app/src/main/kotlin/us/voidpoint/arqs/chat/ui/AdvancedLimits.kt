package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
    fun reset(to: LimitSettings) {
        packet = to.packetKib?.toString().orEmpty()
        sends = to.sendsPerMinute?.toString().orEmpty()
    }
    val unsaved = packet != limits.packetKib?.toString().orEmpty() || sends != limits.sendsPerMinute?.toString().orEmpty()
    SettingsPage("Advanced limits", rememberLeave(model, unsaved) { reset(limits) }) {
        Tiles(note = "Only for a server you know allows more. A value that is too high slows transfers down or is refused.") {
            limits.refusedPacketKib?.let { row { InfoRow(refusedPacketText(it)) } }
            row {
                ContentRow {
                    SettingsField(
                        "Packet size in KiB (default 1024)", packet, if (packetOk) null else "From 16 to 16384.", KeyboardType.Number,
                    ) { packet = it }
                    SettingsField(
                        "Sends per minute (default 1200)", sends, if (sendsOk) null else "From 10 to 100000.", KeyboardType.Number,
                    ) { sends = it }
                    WideOutlinedButton("Save limits", enabled = packetOk && sendsOk) {
                        model.submit(Command.SetLimits(packetValue, sendsValue)) { model.message = "Saved." }
                    }
                }
            }
            row {
                ActionRow("Reset to default", enabled = limits.packetKib != null || limits.sendsPerMinute != null) {
                    reset(LimitSettings())
                    model.submit(Command.SetLimits(null, null)) { model.message = "Saved." }
                }
            }
        }
    }
}

fun refusedPacketText(kib: Int): String =
    "The server refused packets of $kib KiB, so 256 KiB is used."
