package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.*

/** Including this user. The engine enforces the same. */
const val GROUP_MIN_PEOPLE = 3
const val GROUP_MAX_PEOPLE = 16
const val GROUP_NAME_BYTES = 128

fun groupNameProblem(name: String): String? =
    if (name.trim().toByteArray().size > GROUP_NAME_BYTES) "That name is too long." else null

fun isOver(state: GroupState) = state == GroupState.Left || state == GroupState.Declined ||
    state == GroupState.Cancelled || state == GroupState.Expired

/** Whether the group has a history to show. Before that, only its setup is shown. */
fun hasChat(state: GroupState) = state == GroupState.Active || state == GroupState.Left

fun groupStateText(view: GroupView): String? = when (view.state) {
    GroupState.Invited -> "Group invitation"
    GroupState.Waiting -> "Waiting for everyone to accept"
    GroupState.Active -> null
    GroupState.Declined -> "Invitation declined"
    GroupState.Cancelled -> "Group cancelled"
    GroupState.Expired -> "Invitation expired"
    GroupState.Left -> "You left this group"
}

fun groupPreview(view: GroupView): String = view.draft?.text?.takeIf { it.isNotBlank() }?.let { "Draft: $it" }
    ?: groupStateText(view) ?: view.preview ?: "No messages yet"

/** Why nothing can be written to an active group; null when it can. */
fun groupBlockedText(view: GroupView): String? = when {
    view.state == GroupState.Left -> "You left this group. It is read-only."
    view.canSend -> null
    view.sendBlockedBy == ErrorCode.Blocked -> "Someone in this group is blocked."
    view.sendBlockedBy == ErrorCode.VerificationRequired ->
        "Someone in this group needs their identity reviewed before you can send."
    view.members.none { !it.isSelf && it.answer != GroupAnswer.Left } -> "Everyone else has left."
    else -> "Messages cannot be sent to this group now."
}

/** One line per member on the setup and details screens. */
fun memberStatus(view: GroupView, member: GroupMemberView): String {
    val pending = view.state == GroupState.Invited || view.state == GroupState.Waiting
    val answer = when (member.answer) {
        GroupAnswer.Left -> "Left"
        GroupAnswer.Cancelled -> "Cancelled"
        GroupAnswer.Declined -> "Declined"
        GroupAnswer.Accepted -> if (pending) "Accepted" else "Member"
        GroupAnswer.None -> if (pending) "No answer yet" else "Member"
    }
    val need = when {
        member.isSelf || member.answer == GroupAnswer.Left || isOver(view.state) -> null
        member.requirement == GroupRequirement.NotPaired -> "You are not paired with them"
        member.requirement == GroupRequirement.Blocked -> "Blocked"
        member.requirement == GroupRequirement.NeedsUpdate -> "Their app needs an update"
        member.requirement == GroupRequirement.SupportUnknown -> "Their app has not said it has groups"
        member.sending && pending -> "Not yet delivered to them"
        else -> null
    }
    return listOfNotNull(answer, need).joinToString(" · ")
}

/** Why this contact cannot be picked for a new group, or null. */
fun groupIneligibility(contact: ConversationSummary): String? = when {
    contact.trust != Trust.Verified -> "Not verified. Pair with them again."
    contact.groupSupport == GroupSupport.No -> "Their app needs an update."
    contact.groupSupport == GroupSupport.Unknown ->
        "Their app has not said it has groups yet. It does so once you have exchanged messages."
    else -> null
}

private const val SHORT_NAME = 24

/** [name] for a line that has more to say after it. Cut between whole characters as they are seen. */
fun shortPerson(name: String): String {
    val breaks = java.text.BreakIterator.getCharacterInstance().apply { setText(name) }
    val end = breaks.next(SHORT_NAME)
    return if (end == java.text.BreakIterator.DONE || end == name.length) name else name.take(end).trimEnd() + "…"
}

/** Who has read an own message, first the one this phone heard of first. What has no time is from before that was kept. */
fun readers(message: Message): List<RecipientDelivery> =
    message.deliveries.filter { it.evidence == Evidence.Read }.sortedWith(compareBy(nullsFirst()) { it.readAt })

/** The recipients of an own message by how far it has come, in the order they are listed. */
fun recipientGroups(message: Message): List<Pair<String, List<RecipientDelivery>>> {
    val has = message.deliveries.filter { it.evidence == Evidence.PeerAccepted }
    val others = message.deliveries.filter { it.evidence != Evidence.Read && it.evidence != Evidence.PeerAccepted }
    return listOf("Read by" to readers(message), "Delivered to" to has, "Not delivered to" to others).filter { it.second.isNotEmpty() }
}

private val QUOTES = Regex("[\"\u201C-\u201F\u00AB\u00BB]")
private val LIKE_SEVERAL = Regex("(?i)\\beveryone\\b|\\s(and|&)\\s|\\+\\s*\\d")

/** In quotation marks, with none inside, when the name could be read as the app's own words for several people. */
private fun reader(name: String): String = shortPerson(name).let {
    val several = LIKE_SEVERAL.containsMatchIn(name.replace('\u00A0', ' ')) || QUOTES.containsMatchIn(name)
    if (several) "“${it.replace(QUOTES, "'")}”" else it
}

/** The line under an own message of a group; null for anything else. */
fun deliveryCount(message: Message): String? {
    val all = message.deliveries
    if (message.direction != Direction.Outgoing || all.isEmpty()) return null
    val read = readers(message)
    val delivered = all.count { it.evidence == Evidence.Read || it.evidence == Evidence.PeerAccepted }
    val declined = all.count { it.transfer?.phase == TransferPhase.Cancelled }
    val failed = all.count {
        it.sendStatus == SendStatus.Failed && it.evidence != Evidence.Read && it.evidence != Evidence.PeerAccepted &&
            it.transfer?.phase != TransferPhase.Cancelled
    }
    val missed = all.count { it.leftBeforeArrival }
    return listOfNotNull(
        when {
            read.isEmpty() -> "Delivered to $delivered of ${all.size}"
            read.size == all.size && read.size >= 3 -> "Read by everyone"
            read.size == 1 -> "Read by ${reader(read[0].label)}"
            read.size == 2 -> "Read by ${reader(read[0].label)} and ${reader(read[1].label)}"
            // Never apart, so that a line break cannot hide how many there are.
            else -> "Read by ${reader(read[0].label)}\u00A0+${read.size - 1}"
        },
        if (declined > 0) "$declined declined or cancelled" else null,
        if (failed > 0) "$failed failed" else null,
        if (missed > 0) "$missed left before it arrived" else null,
    ).joinToString(" · ")
}

/** How far a message, or the copy of a file, is for one member. */
fun recipientStatus(delivery: RecipientDelivery, file: Boolean = false): String = when {
    delivery.leftBeforeArrival -> "Left before it arrived"
    delivery.transfer?.let(::copyText) != null -> copyText(delivery.transfer!!)!!
    file && delivery.transfer == null && delivery.sendStatus == SendStatus.Failed -> "Their app cannot receive files in groups yet"
    else -> delivery(Direction.Outgoing, delivery.evidence, delivery.sendStatus)!!.label
}

/** The groups this user is taken out of by blocking or removing [contact]. */
fun groupsEndedWith(groups: List<GroupView>, contact: ContactId): List<String> = groups.filter { view ->
    (view.state == GroupState.Active || view.state == GroupState.Waiting) &&
        view.members.any { it.contact == contact && it.answer != GroupAnswer.Left }
}.map { it.title }

fun groupErrorText(error: ChatError): String = when (error.code) {
    ErrorCode.Blocked -> "Someone you picked is blocked."
    ErrorCode.VerificationRequired -> "Pair with everyone you picked first."
    ErrorCode.Unsupported -> "Someone you picked has an app without groups."
    ErrorCode.RateLimited -> "Too many group invitations are waiting already."
    else -> errorText(error)
}

/** Contacts and groups in one list, recent activity first. */
sealed interface ChatRow {
    val id: ConversationId
    val at: java.time.Instant?

    data class Direct(val summary: ConversationSummary) : ChatRow {
        override val id get() = summary.id
        override val at get() = summary.updatedAt
    }

    data class Group(val view: GroupView) : ChatRow {
        override val id get() = view.conversation
        override val at get() = view.updatedAt
    }
}

fun chatList(conversations: List<ConversationSummary>, groups: List<GroupView>): List<ChatRow> =
    (conversations.map { ChatRow.Direct(it) } + groups.map { ChatRow.Group(it) })
        .sortedWith(compareByDescending<ChatRow> { it.at }.thenBy { it.id.value })
