package us.voidpoint.arqs.chat.contract

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/** Offline fixture. Scenario changes represent supplied test evidence. */
class ScenarioEngine(
    private val now: () -> Instant = { Instant.EPOCH },
    contacts: List<ContactView> = emptyList(),
    initialMessages: Map<ConversationId, List<Message>> = emptyMap(),
    groups: List<GroupView> = emptyList(),
    override val groupsAvailable: Boolean = groups.isNotEmpty(),
    private val groupSupport: Map<ContactId, GroupSupport> = emptyMap(),
) : ChatEngine {
    private val groupViews = MutableStateFlow(groups)
    override val groups = groupViews.asStateFlow()

    /** Group commands as they were submitted; scenarios set the outcome with [showGroups]. */
    val groupCommands = mutableListOf<Command<*>>()

    fun showGroups(views: List<GroupView>) {
        groupViews.value = views
    }

    private val contacts = MutableStateFlow(contacts.associateBy { it.id })
    private val messages = MutableStateFlow(initialMessages)
    private val sessions = MutableStateFlow<Map<SessionId, PairingView>>(emptyMap())
    private val drafts = mutableMapOf<ConversationId, Draft?>()
    private val requests = mutableMapOf<UUID, SendText>()
    private var sequence = initialMessages.values.flatten().maxOfOrNull { it.order } ?: 0
    private val setup = MutableStateFlow(Installation(IdentityStatus.Available, EnrollmentStatus.Active, "Fixture", null, null, null))
    private val prefs = MutableStateFlow(Preferences(Appearance.System, DEFAULT_THEME, true, false))
    private val summaries = MutableStateFlow(summaries())
    private val diagnostic = MutableStateFlow(Diagnostics(EnrollmentStatus.Active, null, null))
    override val installation = setup.asStateFlow()
    override val preferences = prefs.asStateFlow()
    override val conversations = summaries.asStateFlow()
    override val diagnostics = diagnostic.asStateFlow()

    override fun contact(id: ContactId) = contacts.map { state ->
        state[id]?.let { Load.Data(it) } ?: Load.Failed(error(ErrorCode.Invalid))
    }

    override fun history(id: ConversationId, window: HistoryWindow) = messages.map { state ->
        val before = window.beforeOrder
        val selected = state[id].orEmpty().filter { before == null || it.order < before }
            .sortedByDescending { it.order }
        val limit = window.limit.coerceIn(1, 100)
        val page = selected.take(limit)
        Load.Data(MessagePage(page, page.lastOrNull()?.order?.takeIf { selected.size > limit }))
    }

    override fun search(query: SearchQuery) = messages.map { state ->
        val matches = state.entries.sortedBy { it.key.value }.flatMap { (conversation, history) ->
            history.sortedByDescending { it.order }.filter { it.text.contains(query.text, ignoreCase = true) }
                .map { SearchHit(conversation, it.id, it.text) }
        }
        val offset = query.after?.toIntOrNull()?.coerceIn(0, matches.size) ?: 0
        val page = matches.drop(offset).take(query.limit.coerceIn(1, 100))
        Load.Data(SearchPage(page, (offset + page.size).takeIf { it < matches.size }?.toString()))
    }

    override fun pairing(id: SessionId) = sessions.map { state ->
        state[id]?.let { Load.Data(it) } ?: Load.Failed(error(ErrorCode.Invalid))
    }

    override suspend fun send(action: SendText): Admission<MessageId> {
        val id = MessageId(action.requestId)
        requests[action.requestId]?.let { previous ->
            return if (previous == action) Admission.Accepted(id) else rejected(ErrorCode.Invalid)
        }
        val contact = contacts.value.values.singleOrNull { it.conversation == action.conversation }
            ?: return rejected(ErrorCode.Invalid)
        if (contact.blocked) return rejected(ErrorCode.Blocked)
        if (contact.route != Route.Active) return rejected(ErrorCode.RouteUnavailable)
        if (action.text.isBlank()) return rejected(ErrorCode.Invalid)
        val existing = messages.value[action.conversation].orEmpty()
        val reply = action.replyTo?.let { target ->
            val text = existing.find { it.id == target }?.text
            Reply(target, text, if (text == null) ReplyAvailability.Missing else ReplyAvailability.Available)
        }
        requests[action.requestId] = action
        replaceHistory(action.conversation, existing + Message(
            id, Direction.Outgoing, action.text, ++sequence, now(), reply, Evidence.Queued, SendStatus.Queued,
        ))
        return Admission.Accepted(id)
    }

    fun setDelivery(conversation: ConversationId, id: MessageId, evidence: Evidence, status: SendStatus) {
        replaceHistory(conversation, messages.value[conversation].orEmpty().map { message ->
            if (message.id != id || message.direction != Direction.Outgoing) message else message.copy(
                evidence = maxOf(message.evidence ?: Evidence.Queued, evidence),
                sendStatus = status,
                retryable = status in setOf(SendStatus.Failed, SendStatus.ConfirmationUnknown),
            )
        })
    }

    fun setContact(contact: ContactView) {
        contacts.value += contact.id to contact
        summaries.value = summaries()
    }

    fun setPairing(view: PairingView) {
        sessions.value += view.id to view
    }

    fun setEnrollment(state: EnrollmentStatus) {
        setup.value = setup.value.copy(enrollment = state)
        diagnostic.value = diagnostic.value.copy(enrollment = state, lastActivity = now())
    }

    override suspend fun importPairing(input: PairingBytes, source: PairingSource): Admission<SessionId> =
        rejected(ErrorCode.Unsupported)

    override suspend fun exportPairing(id: SessionId): Admission<PairingBytes> = rejected(ErrorCode.Unsupported)

    // Each supported command returns the result required by its Command<T> declaration.
    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> submit(command: Command<T>): Admission<T> = when (command) {
        is Command.SetLimits -> Admission.Accepted(Unit)
        is Command.CreateGroup -> {
            groupCommands += command
            @Suppress("UNCHECKED_CAST")
            (Admission.Accepted(ConversationId(command.requestId)) as Admission<T>)
        }
        is Command.AcceptGroup, is Command.DeclineGroup, is Command.CancelGroup, is Command.LeaveGroup,
        is Command.DeleteGroup, is Command.RetryGroup, is Command.SetGroupMute, is Command.RenameGroup,
        -> {
            groupCommands += command
            @Suppress("UNCHECKED_CAST")
            (Admission.Accepted(Unit) as Admission<T>)
        }
        is Command.UpdatePreferences -> {
            prefs.value = command.preferences
            Admission.Accepted(Unit)
        }
        is Command.SaveDraft -> {
            drafts[command.conversation] = command.draft
            summaries.value = summaries()
            Admission.Accepted(Unit)
        }
        is Command.CancelPairing -> {
            val view = sessions.value[command.session]
            if (view == null) rejected(ErrorCode.Invalid) else {
                setPairing(view.copy(stage = PairingStage.Cancelled, review = null))
                Admission.Accepted(Unit)
            }
        }
        is Command.ApprovePairing -> {
            val view = sessions.value[command.session]
            when {
                view?.stage == PairingStage.Cancelled -> rejected(ErrorCode.Cancelled)
                view?.stage != PairingStage.Review || view.review != command.review -> rejected(ErrorCode.PairingMismatch)
                else -> rejected(ErrorCode.Unsupported)
            }
        }
        is Command.RetryMessage -> {
            val message = messages.value[command.conversation]?.find { it.id == command.message }
            if (message?.retryable != true) rejected(ErrorCode.Invalid) else {
                setDelivery(command.conversation, message.id, message.evidence ?: Evidence.Queued, SendStatus.Queued)
                Admission.Accepted(OperationId(message.id.value))
            }
        }
        else -> rejected(ErrorCode.Unsupported)
    } as Admission<T>

    private fun replaceHistory(id: ConversationId, history: List<Message>) {
        messages.value += id to history
        summaries.value = summaries()
    }

    private fun summaries() = contacts.value.values.map { contact ->
        val latest = messages.value[contact.conversation]?.maxByOrNull { it.order }
        ConversationSummary(
            contact.conversation, contact.id, contact.nickname ?: contact.peerName.orEmpty(), contact.avatar,
            latest?.text, latest?.timestamp, 0, contact.muted, contact.trust, contact.route,
            drafts[contact.conversation], latest?.evidence,
            groupSupport = groupSupport[contact.id] ?: GroupSupport.Unknown,
        )
    }.sortedWith(compareByDescending<ConversationSummary> { it.updatedAt }.thenBy { it.id.value })

    private fun error(code: ErrorCode) = ChatError(code, false, NextAction.None)
    private fun rejected(code: ErrorCode) = Admission.Rejected(error(code))
}
