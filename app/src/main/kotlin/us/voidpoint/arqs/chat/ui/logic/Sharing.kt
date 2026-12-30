package us.voidpoint.arqs.chat.ui.logic

import android.net.Uri
import us.voidpoint.arqs.chat.contract.ConversationSummary
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.contract.Trust

/** What another app shared. [problem] is about what could not be taken over. */
class Shared(val text: String?, val files: List<Uri>, val problem: String? = null) {
    val empty: Boolean get() = text == null && files.isEmpty()
}

/** What to do with shared text where an unsent message is already waiting. */
enum class SharedText { Add, Replace }

fun sharedText(draft: String, text: String, how: SharedText): String =
    if (draft.isBlank() || how == SharedText.Replace) text else draft.trimEnd() + "\n" + text

fun sharedSummary(shared: Shared): String = listOfNotNull(
    when (shared.files.size) {
        0 -> null
        1 -> "1 file"
        else -> "${shared.files.size} files"
    },
    shared.text?.let { "text" },
).joinToString(" and ")

/** Why [shared] cannot go to this chat, or null when it can. */
fun shareProblem(row: ConversationSummary, shared: Shared): String? = when {
    row.trust != Trust.Verified -> "You have to pair again first"
    shared.files.isNotEmpty() && !row.acceptsFiles -> "This person cannot receive files yet"
    else -> null
}

fun shareProblem(group: GroupView, shared: Shared): String? = when {
    group.state != GroupState.Active -> groupBlockedText(group) ?: "Messages cannot be sent to this group now"
    shared.files.isNotEmpty() && !group.canSendFiles -> "This group cannot receive files now"
    else -> null
}
