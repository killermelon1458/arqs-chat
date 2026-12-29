package us.voidpoint.arqs.chat.ui.logic

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import us.voidpoint.arqs.chat.contract.DeliveryProblem
import us.voidpoint.arqs.chat.contract.Diagnostics

private val TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss")

fun timeText(at: Instant?, zone: ZoneId = ZoneId.systemDefault()): String =
    at?.let { TIME.format(it.atZone(zone)) } ?: "none yet"

fun problemText(problem: DeliveryProblem): String = "${problem.what}: ${problem.reason}"

/** What can be copied about delivery. It names no identity, contact or message. */
fun diagnosticsReport(
    diagnostics: Diagnostics,
    version: String,
    android: String,
    stalls: List<String> = emptyList(),
): String = buildString {
    appendLine("ARQS Chat $version, Android $android")
    appendLine("Enrollment: ${diagnostics.enrollment}")
    appendLine("Connection problem: ${diagnostics.connection?.name ?: "none"}")
    appendLine("Last successful send: ${timeText(diagnostics.lastSentAt)}")
    appendLine("Last successful receive: ${timeText(diagnostics.lastReceivedAt)}")
    appendLine("Failing now: ${diagnostics.problem?.let(::problemText) ?: "nothing"}")
    appendLine("Last error: ${diagnostics.lastProblem?.let { problemText(it) + " (" + timeText(it.at) + ")" } ?: "none"}")
    diagnostics.error?.let { appendLine("Enrollment problem: ${it.code.name}") }
    appendLine("Lost: ${diagnostics.lostMessages}, waiting: ${diagnostics.waitingMessages}")
    if (diagnostics.refusedGroupEvents > 0) appendLine("Group events refused: ${diagnostics.refusedGroupEvents}")
    appendLine("Background transfer stalls: " + if (stalls.isEmpty()) "none" else "")
    stalls.forEach { appendLine(it) }
}
