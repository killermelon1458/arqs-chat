package us.voidpoint.arqs.chat.fake

import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.awaitingApproval
import us.voidpoint.arqs.chat.ui.logic.outstandingInvitation

/**
 * FAKE engine for UI development only. Nothing here touches a network, a key or a database, and no
 * "approval" or "delivery" shown by it is real. Unsupported commands are rejected, never faked.
 */
class DemoEngine private constructor(private val base: ScenarioEngine) : ChatEngine by base {
    constructor() : this(seed())

    private val setup = MutableStateFlow(
        Installation(IdentityStatus.Uninitialized, EnrollmentStatus.Unconfigured, null, null, null, null),
    )
    private val views = mutableMapOf<SessionId, PairingView>()
    override val installation = setup.asStateFlow()

    private val imports = mutableMapOf<String, SessionId>()

    // Pairing stages, route values and refusals follow the pairing coordinator.
    override suspend fun exportPairing(id: SessionId): Admission<PairingBytes> {
        val view = views[id] ?: return rejected(ErrorCode.Invalid)
        if (view.stage == PairingStage.Cancelled || view.stage == PairingStage.Expired) {
            return rejected(ErrorCode.Cancelled)
        }
        val responder = view.role == PairingRole.Responder
        if (responder && view.stage != PairingStage.Paired) return rejected(ErrorCode.VerificationRequired)
        val kind = if (responder) "response" else "invitation"
        return Admission.Accepted(PairingBytes((PREFIX + coded("$kind-${view.mode.name}-${id.value}")).toByteArray()))
    }

    override suspend fun importPairing(input: PairingBytes, source: PairingSource): Admission<SessionId> {
        val text = input.copyBytes().toString(Charsets.UTF_8)
        if (!text.startsWith(PREFIX)) return rejected(ErrorCode.Invalid)
        imports[text]?.let { if (views[it]?.stage != PairingStage.Cancelled) return Admission.Accepted(it) }
        val parts = String(Base64.getUrlDecoder().decode(text.removePrefix(PREFIX))).split('-')
        val mode = PairingMode.entries.find { it.name == parts.getOrNull(1) } ?: return rejected(ErrorCode.Invalid)
        val view = if (parts[0] == "response") {
            val waiting = views.values.lastOrNull { it.mode == mode && outstandingInvitation(it) }
                ?: return rejected(ErrorCode.PairingMismatch)
            waiting.copy(
                stage = PairingStage.Response, fingerprint = FINGERPRINT, source = source,
                review = ReviewHandle(UUID.randomUUID()), displayHint = "Fake peer",
            )
        } else {
            PairingView(
                SessionId(UUID.randomUUID()), mode, PairingRole.Responder, PairingStage.Review,
                Instant.now().plusSeconds(600), FINGERPRINT, source, ReviewHandle(UUID.randomUUID()),
                Route.Missing, false, "Fake peer",
            )
        }
        publish(view)
        imports[text] = view.id
        return Admission.Accepted(view.id)
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> submit(command: Command<T>): Admission<T> = when (command) {
        is Command.Initialize -> {
            setup.value = setup.value.copy(
                identity = IdentityStatus.Available, displayName = command.displayName,
                fingerprint = FINGERPRINT, enrollment = EnrollmentStatus.Active,
            )
            accepted(OperationId(UUID.randomUUID()))
        }
        is Command.SetServer -> server(command.httpsOrigin)
        is Command.ConfirmServerSwitch -> server(command.httpsOrigin)
        is Command.RetryEnrollment -> {
            setup.value = setup.value.copy(enrollment = EnrollmentStatus.Active)
            accepted(OperationId(UUID.randomUUID()))
        }
        is Command.SetOwnName -> {
            setup.value = setup.value.copy(displayName = command.name)
            accepted(Unit)
        }
        is Command.ShareAvatar -> {
            val current = setup.value
            if (current.avatar == null) rejected(ErrorCode.Invalid)
            else {
                setup.value = current.copy(avatarAwaitingConsent = false)
                accepted(Unit)
            }
        }
        is Command.SetNickname -> contact(command.contact) { it.copy(nickname = command.name) }
        is Command.SetMute -> contact(command.contact) { it.copy(muted = command.muted) }
        is Command.SetBlocked -> contact(command.contact) { it.copy(blocked = command.blocked) }
        is Command.Disconnect -> {
            contact(command.contact) { it.copy(route = Route.Disconnected) }
            accepted(OperationId(UUID.randomUUID()))
        }
        is Command.StartPairing -> {
            val id = SessionId(UUID.randomUUID())
            val identityOnly = command.mode == PairingMode.IdentityOnly
            publish(
                PairingView(
                    id, command.mode, PairingRole.Initiator,
                    if (identityOnly) PairingStage.IdentityOnly else PairingStage.Invitation,
                    Instant.now().plusSeconds(600), null, null, ReviewHandle(UUID.randomUUID()),
                    if (identityOnly) Route.Missing else Route.Pending, false,
                ),
            )
            accepted(id)
        }
        is Command.ResumePairing -> session(command.session, { true }) { it }
        is Command.ClosePairing -> accepted(Unit)
        is Command.CancelPairing -> session(command.session, { it.stage != PairingStage.Paired }, ::cancelled)
        is Command.DeclinePairing -> session(command.session, { it.stage != PairingStage.Paired }, ::cancelled)
        is Command.DiscardPending -> session(command.session, { it.route != Route.Active }, ::cancelled)
        is Command.KeepIdentityOnly -> session(command.session, ::needsRoute) { it.copy(route = Route.Missing) }
        is Command.RetryPairingRoute -> {
            val view = views[command.session]
            if (view == null || !needsRoute(view)) rejected(ErrorCode.Invalid)
            else accepted(OperationId(UUID.randomUUID()))
        }
        is Command.ApprovePairing -> {
            val view = views[command.session]
            when {
                view == null || !awaitingApproval(view) || view.review != command.review ->
                    rejected(ErrorCode.Invalid)
                else -> {
                    publish(
                        view.copy(
                            stage = PairingStage.Paired,
                            route = if (view.mode == PairingMode.IdentityOnly) Route.Missing else Route.Pending,
                            remoteCompletionKnown = view.role == PairingRole.Initiator,
                        ),
                    )
                    accepted(OperationId(UUID.randomUUID()))
                }
            }
        }
        else -> base.submit(command)
    } as Admission<T>

    private fun server(origin: String): Admission<OperationId> {
        setup.value = setup.value.copy(serverOrigin = origin, enrollment = EnrollmentStatus.Active)
        return accepted(OperationId(UUID.randomUUID()))
    }

    private suspend fun contact(id: ContactId, change: (ContactView) -> ContactView): Admission<Unit> {
        val current = (base.contact(id).first() as? Load.Data)?.value ?: return rejected(ErrorCode.Invalid)
        base.setContact(change(current))
        return accepted(Unit)
    }

    private fun session(
        id: SessionId,
        allowed: (PairingView) -> Boolean,
        change: (PairingView) -> PairingView,
    ): Admission<Unit> {
        val view = views[id]?.takeIf(allowed) ?: return rejected(ErrorCode.Invalid)
        publish(change(view))
        return accepted(Unit)
    }

    private fun cancelled(view: PairingView) = view.copy(stage = PairingStage.Cancelled)

    private fun needsRoute(view: PairingView) = view.stage == PairingStage.Paired &&
        view.mode != PairingMode.IdentityOnly && view.route == Route.Pending

    private fun publish(view: PairingView) {
        views[view.id] = view
        base.setPairing(view)
    }

    private fun <T> accepted(value: T): Admission<T> = Admission.Accepted(value)
    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
    private fun normalized(value: String?) =
        value.orEmpty().filterNot { it == ' ' || it == ':' || it == '-' }.lowercase()

    companion object {
        /** The form of real pairing data, so that codes can be made of it. */
        const val PREFIX = "arqschat1:"
        fun coded(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        const val FINGERPRINT = "0000 1111 2222 3333 4444 5555 6666 7777"

        fun seed(): ScenarioEngine {
            fun uuid(n: Long) = UUID(0, n)
            fun person(n: Long, name: String, route: Route, blocked: Boolean) = ContactView(
                ContactId(uuid(n)), ConversationId(uuid(100 + n)), name, null, null, FINGERPRINT,
                Trust.Verified, route, "https://arqs.voidpoint.us", blocked, false,
            )
            val contacts = listOf(
                person(1, "Alice (fake)", Route.Active, false),
                person(2, "Bob (fake)", Route.Disconnected, false),
                person(3, "Carol (fake)", Route.Active, true),
            )
            val start = Instant.parse("2026-01-01T12:00:00Z")
            fun message(
                n: Long, text: String, direction: Direction, evidence: Evidence?, status: SendStatus?,
                reply: Reply? = null,
            ) = Message(
                MessageId(uuid(1000 + n)), direction, text, n, start.plusSeconds(n * 600), reply, evidence,
                status, status == SendStatus.Failed || status == SendStatus.ConfirmationUnknown,
            )
            val history = listOf(
                message(1, "Hello from the fake engine", Direction.Incoming, null, null),
                message(2, "Queued example", Direction.Outgoing, Evidence.Queued, SendStatus.Waiting),
                message(3, "Accepted example", Direction.Outgoing, Evidence.ServerAccepted, SendStatus.Sending),
                message(4, "Delivered example\nsecond line", Direction.Outgoing, Evidence.PeerAccepted, SendStatus.Settled),
                message(
                    5, "Read example with a reply", Direction.Outgoing, Evidence.Read, SendStatus.Settled,
                    Reply(MessageId(uuid(1001)), "Hello from the fake engine", ReplyAvailability.Available),
                ),
                message(6, "Failed example", Direction.Outgoing, Evidence.Queued, SendStatus.Failed),
                message(7, "Unconfirmed example", Direction.Outgoing, Evidence.ServerAccepted, SendStatus.ConfirmationUnknown),
            )
            return ScenarioEngine(
                now = Instant::now,
                initialMessages = mapOf(contacts[0].conversation to history),
            ).also { engine -> contacts.forEach(engine::setContact) }
        }
    }
}
