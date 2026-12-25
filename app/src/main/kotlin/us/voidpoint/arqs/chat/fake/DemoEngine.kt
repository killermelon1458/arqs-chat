package us.voidpoint.arqs.chat.fake

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import us.voidpoint.arqs.chat.contract.*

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

    override suspend fun exportPairing(id: SessionId): Admission<PairingBytes> {
        val view = views[id] ?: return rejected(ErrorCode.Invalid)
        val kind = if (view.role == PairingRole.Responder) "response" else "invitation"
        return Admission.Accepted(PairingBytes("$PREFIX$kind-${id.value}".toByteArray()))
    }

    override suspend fun importPairing(input: PairingBytes, source: PairingSource): Admission<SessionId> {
        val text = input.copyBytes().toString(Charsets.UTF_8)
        if (!text.startsWith(PREFIX)) return rejected(ErrorCode.Invalid)
        val waiting = views.values.lastOrNull {
            it.role == PairingRole.Initiator && it.stage == PairingStage.Invitation
        }
        val id = if (text.startsWith("${PREFIX}response") && waiting != null) waiting.id else SessionId(UUID.randomUUID())
        val role = if (id == waiting?.id) PairingRole.Initiator else PairingRole.Responder
        publish(
            PairingView(
                id, waiting?.mode ?: PairingMode.Combined, role, PairingStage.Review,
                Instant.now().plusSeconds(600), FINGERPRINT, source, ReviewHandle(UUID.randomUUID()),
                Route.Missing, false, "Fake peer",
            ),
        )
        return Admission.Accepted(id)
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
        is Command.SetNickname -> contact(command.contact) { it.copy(nickname = command.name) }
        is Command.SetMute -> contact(command.contact) { it.copy(muted = command.muted) }
        is Command.SetBlocked -> contact(command.contact) { it.copy(blocked = command.blocked) }
        is Command.Disconnect -> {
            contact(command.contact) { it.copy(route = Route.Disconnected) }
            accepted(OperationId(UUID.randomUUID()))
        }
        is Command.StartPairing -> {
            val id = SessionId(UUID.randomUUID())
            publish(
                PairingView(
                    id, command.mode, PairingRole.Initiator, PairingStage.Invitation,
                    Instant.now().plusSeconds(600), null, null, null, Route.Missing, false,
                ),
            )
            accepted(id)
        }
        is Command.ResumePairing -> session(command.session) { it }
        is Command.ClosePairing -> accepted(Unit)
        is Command.CancelPairing -> session(command.session) { it.copy(stage = PairingStage.Cancelled, review = null) }
        is Command.DeclinePairing -> session(command.session) { it.copy(stage = PairingStage.Cancelled, review = null) }
        is Command.DiscardPending -> session(command.session) { it.copy(stage = PairingStage.Cancelled, review = null) }
        is Command.KeepIdentityOnly -> session(command.session) {
            it.copy(stage = PairingStage.IdentityOnly, route = Route.Missing)
        }
        is Command.RetryPairingRoute -> {
            session(command.session) { it.copy(route = Route.Pending) }
            accepted(OperationId(UUID.randomUUID()))
        }
        is Command.ApprovePairing -> {
            val view = views[command.session]
            when {
                view?.stage != PairingStage.Review || view.review != command.review ->
                    rejected(ErrorCode.PairingMismatch)
                command.verification == Verification.IndependentFingerprint &&
                    normalized(command.matchedFingerprint) != normalized(view.fingerprint) ->
                    rejected(ErrorCode.VerificationRequired)
                else -> {
                    val next = if (view.role == PairingRole.Responder) PairingStage.Response else PairingStage.Paired
                    publish(view.copy(stage = next, review = null))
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

    private fun session(id: SessionId, change: (PairingView) -> PairingView): Admission<Unit> {
        val view = views[id] ?: return rejected(ErrorCode.Invalid)
        publish(change(view))
        return accepted(Unit)
    }

    private fun publish(view: PairingView) {
        views[view.id] = view
        base.setPairing(view)
    }

    private fun <T> accepted(value: T): Admission<T> = Admission.Accepted(value)
    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
    private fun normalized(value: String?) =
        value.orEmpty().filterNot { it == ' ' || it == ':' || it == '-' }.lowercase()

    private companion object {
        const val PREFIX = "FAKE-PAIRING-"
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
