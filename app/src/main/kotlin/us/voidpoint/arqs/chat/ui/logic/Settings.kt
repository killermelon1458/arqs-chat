package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.*

/** Something that needs the user, and the page where it can be solved. */
data class Attention(val title: String, val text: String?, val opens: Section)

fun attention(installation: Installation, diagnostics: Diagnostics, notifications: Boolean): List<Attention> = buildList {
    if (installation.serverKeyLost) add(Attention("The saved server key is lost", "Connect again to send and receive", Section.Server))
    else if (installation.enrollment == EnrollmentStatus.Uncertain) {
        add(Attention("The server has not confirmed this phone yet", null, Section.Server))
    }
    if (diagnostics.lostMessages > 0) {
        add(Attention("Received data was lost", "Ask your contacts to send again if something is missing", Section.Diagnostics))
    }
    diagnostics.connection?.let { add(Attention("No connection to the server", connectionText(it), Section.Diagnostics)) }
    if (!notifications) add(Attention("Notifications are off", "You will not be told about new messages", Section.Notifications))
}

fun enrollmentText(status: EnrollmentStatus) = when (status) {
    EnrollmentStatus.Unconfigured -> "Not configured"
    EnrollmentStatus.Pending -> "Enrolling"
    EnrollmentStatus.Active -> "Enrolled"
    EnrollmentStatus.Unreachable -> "Not connected yet"
    EnrollmentStatus.Uncertain -> "Unconfirmed"
}

fun serverText(installation: Installation, diagnostics: Diagnostics): String {
    val state = when {
        installation.serverKeyLost -> "Key lost"
        installation.enrollment != EnrollmentStatus.Active -> enrollmentText(installation.enrollment)
        diagnostics.connection != null || diagnostics.unreached -> "Not connected"
        diagnostics.reconnecting -> "Connecting"
        else -> "Connected"
    }
    return listOfNotNull(installation.serverOrigin?.removePrefix("https://"), state).joinToString(" · ")
}

fun serverLimitsText(limits: LimitSettings): String = listOfNotNull(
    limits.packetKib?.let { "Packets $it KiB" }, limits.sendsPerMinute?.let { "$it sends per minute" },
).joinToString(" · ").ifEmpty { "Default" }

fun privacyText(preferences: Preferences, held: List<HeldContact>): String {
    val blocked = held.count { it.blocked }
    val unfinished = held.count { !it.blocked && it.cleanupPending }
    return listOfNotNull(
        "Read receipts " + if (preferences.sendReadReceipts) "on" else "off",
        if (blocked > 0) "$blocked blocked" else null, if (unfinished > 0) "$unfinished not fully removed" else null,
    ).joinToString(" · ")
}

/** What is wrong now. What once was is on the page. */
fun problemsText(diagnostics: Diagnostics): String {
    val count = listOf(
        diagnostics.connection != null, diagnostics.problem != null, diagnostics.lostMessages > 0, diagnostics.unreadablePairings.isNotEmpty(),
    ).count { it }
    return if (count == 0) "No problems" else if (count == 1) "1 problem" else "$count problems"
}

/** Paragraphs without line breaks, indentation and ruled lines. Only lists, which are indented, keep their lines. */
fun paragraphs(text: String): List<String> = text.replace("\r", "").split(Regex("\n[ \t]*\n+")).filter { it.isNotBlank() }.map { part ->
    val lines = part.trim('\n').lines().filterNot { it.length > 9 && it.all { c -> c == '-' } }
    lines.joinToString(if (lines.drop(1).any { it.startsWith(" ") }) "\n" else " ") { it.trim() }
}.filter { it.isNotEmpty() }
