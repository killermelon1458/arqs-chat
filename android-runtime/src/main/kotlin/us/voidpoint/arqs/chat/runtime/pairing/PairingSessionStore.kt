package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingRole
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.PairingView
import us.voidpoint.arqs.chat.contract.ReviewHandle
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionDao
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.e2ee.InvitationId
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID

/** Why a stored session row cannot currently be read. The row is always preserved. */
enum class UnreadableSession {
    /** Key or storage temporarily unavailable; retry later. */
    Unavailable,
    /** The protecting key is reported permanently lost or the row failed authentication. */
    KeyRejected,
    /** The row authenticated but does not decode to a session for this identifier. */
    Corrupt,
}

/**
 * A protected session exists but cannot be read. Carries no artifact or key material. [rowId]
 * names the stored row, including one whose identifier is itself damaged.
 */
class PairingSessionUnreadableException(
    val sessionId: SessionId?,
    val reason: UnreadableSession,
    val rowId: String = sessionId?.value?.toString().orEmpty(),
) : RuntimeException("pairing session unreadable: $reason")

/**
 * The audit record of a permanently unreadable row that the user set aside. The row itself is kept
 * unchanged. What it claimed cannot be known, so everything it could have claimed stays contested:
 * the relationships that existed when it was quarantined, and, for links found only by endpoint
 * pair, the sessions that existed then.
 */
data class QuarantinedSession(
    val rowId: String,
    val sessionId: SessionId?,
    val reason: UnreadableSession,
    val quarantinedAtMs: Long,
    val contestedRelationshipIds: Set<String>,
    val contemporarySessionIds: Set<String>,
)

/** Outcome of [PairingSessionStore.quarantine]. */
sealed interface QuarantineOutcome {
    data class Quarantined(val record: QuarantinedSession) : QuarantineOutcome
    data object NotFound : QuarantineOutcome
    data object Readable : QuarantineOutcome

    /** The row may be readable later, so it is left alone. */
    data class Unavailable(val cause: PairingSessionUnreadableException) : QuarantineOutcome
}

/** Every stored row: readable, unreadable, or set aside by the user. */
data class SessionScan(
    val sessions: List<PairingSession>,
    val unreadable: List<PairingSessionUnreadableException>,
    val quarantined: List<QuarantinedSession> = emptyList(),
)

/** Row identifier prefix of quarantine records, which share the session table. */
private const val QUARANTINE = "quarantine:"

/**
 * Persistent store for pairing sessions. Implementations must be durable across process restart
 * so pending/expired pairing states survive restart. No artifact or link code is stored plaintext.
 */
interface PairingSessionStore {
    fun save(session: PairingSession)
    /** Null only when no row exists; throws [PairingSessionUnreadableException] otherwise. */
    fun load(sessionId: SessionId): PairingSession?
    fun delete(sessionId: SessionId)
    fun scan(): SessionScan

    /**
     * Sets aside a permanently unreadable row without changing it. Repeating it returns the first
     * record unchanged.
     */
    fun quarantine(rowId: String, relationshipIds: Set<String>, nowMs: Long): QuarantineOutcome

    /** Readable pending sessions. Use [scan] where unreadable rows matter. */
    fun listPending(): List<PairingSession> = scan().sessions.filter { it.isPending() }
}

/**
 * Persistent store for pairing sessions backed by the approved Room [PairingSessionDao].
 * Sessions are serialized and encrypted/authenticated with the injected [KeyProtector], using the
 * session id as associated data. No invitation/response artifact or link code is ever stored
 * plaintext.
 */
class ChatStorePairingSessionStore(
    private val chatStore: ChatStore,
    private val keyProtector: KeyProtector,
) : PairingSessionStore {
    private val dao: PairingSessionDao = chatStore.pairingSessionDao()
    private val json = Json { ignoreUnknownKeys = true }

    override fun save(session: PairingSession) {
        val payload = protect(session)
        chatStore.inTransaction {
            dao.saveSession(PairingSessionEntity(id = session.id.value.toString(), protectedPayload = payload))
            // A session that could be read and saved again is no longer quarantined.
            dao.deleteSession(QUARANTINE + session.id.value)
        }
    }

    override fun load(sessionId: SessionId): PairingSession? {
        val entity = chatStore.inTransaction { dao.session(sessionId.value.toString()) }
        return entity?.let { unprotect(it.protectedPayload, sessionId) }
    }

    override fun delete(sessionId: SessionId) {
        chatStore.inTransaction { dao.deleteSession(sessionId.value.toString()) }
    }

    override fun scan(): SessionScan {
        val (markers, rows) = chatStore.inTransaction { dao.sessions() }.partition { it.id.startsWith(QUARANTINE) }
        // A damaged record is ignored, which leaves its row unreadable and blocking.
        val records = markers.mapNotNull(::record).associateBy { it.rowId }
        val sessions = mutableListOf<PairingSession>()
        val unreadable = mutableListOf<PairingSessionUnreadableException>()
        val readable = mutableSetOf<String>()
        for (entity in rows) {
            try {
                sessions += read(entity)
                readable += entity.id
            } catch (e: PairingSessionUnreadableException) {
                if (entity.id !in records) unreadable += e
            }
        }
        // A record outlives a missing row: absence is not evidence that nothing was claimed.
        return SessionScan(sessions, unreadable, records.values.filter { it.rowId !in readable })
    }

    override fun quarantine(rowId: String, relationshipIds: Set<String>, nowMs: Long): QuarantineOutcome =
        chatStore.inTransaction {
            val entity = dao.session(rowId).takeUnless { rowId.startsWith(QUARANTINE) }
                ?: return@inTransaction QuarantineOutcome.NotFound
            val failure = try {
                read(entity)
                return@inTransaction QuarantineOutcome.Readable
            } catch (e: PairingSessionUnreadableException) {
                e
            }
            dao.session(QUARANTINE + rowId)?.let(::record)?.let {
                return@inTransaction QuarantineOutcome.Quarantined(it)
            }
            if (failure.reason == UnreadableSession.Unavailable) {
                return@inTransaction QuarantineOutcome.Unavailable(failure)
            }
            val record = QuarantinedSession(
                rowId = rowId, sessionId = failure.sessionId, reason = failure.reason, quarantinedAtMs = nowMs,
                contestedRelationshipIds = relationshipIds,
                contemporarySessionIds = dao.sessions().map { it.id }
                    .filter { it != rowId && !it.startsWith(QUARANTINE) }.toSet(),
            )
            // Identifiers only, so the record stays auditable when the protector cannot be used.
            val payload = buildJsonObject {
                put("reason", JsonPrimitive(record.reason.name))
                put("quarantined_at_ms", JsonPrimitive(record.quarantinedAtMs))
                put("relationships", JsonArray(record.contestedRelationshipIds.map { JsonPrimitive(it) }))
                put("sessions", JsonArray(record.contemporarySessionIds.map { JsonPrimitive(it) }))
            }.toString().toByteArray(Charsets.UTF_8)
            dao.saveSession(PairingSessionEntity(id = QUARANTINE + rowId, protectedPayload = payload))
            QuarantineOutcome.Quarantined(record)
        }

    private fun record(marker: PairingSessionEntity): QuarantinedSession? = runCatching {
        val obj = json.parseToJsonElement(String(marker.protectedPayload, Charsets.UTF_8)).jsonObject
        val rowId = marker.id.removePrefix(QUARANTINE)
        QuarantinedSession(
            rowId = rowId,
            sessionId = sessionIdOf(rowId),
            reason = UnreadableSession.valueOf(requireNotNull(obj["reason"]).jsonPrimitive.content),
            quarantinedAtMs = requireNotNull(obj["quarantined_at_ms"]).jsonPrimitive.content.toLong(),
            contestedRelationshipIds = requireNotNull(obj["relationships"]).jsonArray
                .map { it.jsonPrimitive.content }.toSet(),
            contemporarySessionIds = requireNotNull(obj["sessions"]).jsonArray
                .map { it.jsonPrimitive.content }.toSet(),
        )
    }.getOrNull()

    private fun sessionIdOf(rowId: String): SessionId? = runCatching { SessionId(UUID.fromString(rowId)) }.getOrNull()

    private fun read(entity: PairingSessionEntity): PairingSession {
        val sessionId = sessionIdOf(entity.id)
            ?: throw PairingSessionUnreadableException(null, UnreadableSession.Corrupt, entity.id)
        return unprotect(entity.protectedPayload, sessionId)
    }

    private fun protect(session: PairingSession): ByteArray {
        val plaintext = serializeSession(session).toByteArray(Charsets.UTF_8)
        val associatedData = session.id.value.toString().toByteArray(Charsets.UTF_8)
        return keyProtector.wrap(plaintext, associatedData)
    }

    private fun unprotect(payload: ByteArray, sessionId: SessionId): PairingSession {
        val associatedData = sessionId.value.toString().toByteArray(Charsets.UTF_8)
        val plaintext = try {
            keyProtector.unwrap(payload, associatedData)
        } catch (e: KeyUnavailableException) {
            val reason = if (e.permanent) UnreadableSession.KeyRejected else UnreadableSession.Unavailable
            throw PairingSessionUnreadableException(sessionId, reason)
        } catch (e: Exception) {
            throw PairingSessionUnreadableException(sessionId, UnreadableSession.Unavailable)
        }
        val session = try {
            deserializeSession(String(plaintext, Charsets.UTF_8))
        } catch (e: Exception) {
            // The cause is dropped: parser messages can quote protected payload text.
            throw PairingSessionUnreadableException(sessionId, UnreadableSession.Corrupt)
        }
        if (session.id != sessionId) {
            throw PairingSessionUnreadableException(sessionId, UnreadableSession.Corrupt)
        }
        return session
    }

    private fun serializeSession(session: PairingSession): String {
        val obj = buildJsonObject {
            put("id", JsonPrimitive(session.id.value.toString()))
            put("mode", JsonPrimitive(pairingModeToString(session.mode)))
            put("role", JsonPrimitive(pairingRoleToString(session.role)))
            put("stage", JsonPrimitive(pairingStageToString(session.stage)))
            session.expiresAt?.let { put("expires_at_ms", JsonPrimitive(it.toEpochMilli())) }
            session.fingerprint?.let { put("fingerprint", JsonPrimitive(it)) }
            session.source?.let { put("source", JsonPrimitive(pairingSourceToString(session.source))) }
            session.review?.let { put("review", JsonPrimitive(session.review.value.toString())) }
            put("route", JsonPrimitive(routeToString(session.route)))
            put("remote_completion_known", JsonPrimitive(session.remoteCompletionKnown))
            session.displayHint?.let { put("display_hint", JsonPrimitive(session.displayHint)) }
            session.error?.let { error ->
                put("error", buildJsonObject {
                    put("code", JsonPrimitive(error.code.name))
                    put("retryable", JsonPrimitive(error.retryable))
                    put("next_action", JsonPrimitive(error.nextAction.name))
                })
            }
            put("exchange_id", JsonPrimitive(session.exchangeId.toString()))
            session.invitationId?.let { put("invitation_id", JsonPrimitive(it.toHex())) }
            session.invitationText?.let { put("invitation_text", JsonPrimitive(it)) }
            session.responseText?.let { put("response_text", JsonPrimitive(it)) }
            session.localIdentityId?.let { put("local_identity_id", JsonPrimitive(it)) }
            session.expectedPeerIdentityId?.let { put("expected_peer_identity_id", JsonPrimitive(it)) }
            session.origin?.let { put("origin", JsonPrimitive(it)) }
            session.routeGeneration?.let { put("route_generation", JsonPrimitive(session.routeGeneration)) }
            session.contactUpdatedAtMs?.let { put("contact_updated_at_ms", JsonPrimitive(session.contactUpdatedAtMs)) }
            session.wrapperText?.let { put("wrapper_text", JsonPrimitive(it)) }
            session.offeredEndpoint?.let { put("offered_endpoint", JsonPrimitive(it)) }
            session.offeredFingerprint?.let { put("offered_fingerprint", JsonPrimitive(it)) }
            session.linkId?.let { put("link_id", JsonPrimitive(it)) }
            session.linkOfferCode?.let { put("link_offer_code", JsonPrimitive(it)) }
            session.linkOfferExpiresAt?.let { put("link_offer_expires_at", JsonPrimitive(session.linkOfferExpiresAt)) }
            session.relationshipId?.let { put("relationship_id", JsonPrimitive(it.toHex())) }
            put("relationship_ownership", JsonPrimitive(session.relationshipOwnership.name))
            put("replacing", JsonPrimitive(session.replacing))
            put("created_at_ms", JsonPrimitive(session.createdAtMs))
            put("route_abandoned", JsonPrimitive(session.routeAbandoned))
            session.localEndpoint?.let { put("local_endpoint", JsonPrimitive(it)) }
            session.contactId?.let { put("contact_id", JsonPrimitive(it)) }
            session.contactRouteId?.let { put("contact_route_id", JsonPrimitive(it)) }
            session.trustMethod?.let { put("trust_method", JsonPrimitive(it.name)) }
            put("trust_cleanup_pending", JsonPrimitive(session.trustCleanupPending))
            put("link_cleanup_pending", JsonPrimitive(session.linkCleanupPending))
            put("redeem_attempted", JsonPrimitive(session.redeemAttempted))
            put("baseline_link_ids", JsonArray(session.baselineLinkIds.map { JsonPrimitive(it) }))
            put("link_owned", JsonPrimitive(session.linkOwned))
            put("retained_link_ids", JsonArray(session.retainedLinkIds.map { JsonPrimitive(it) }))
            put("stray_link_ids", JsonArray(session.strayLinkIds.map { JsonPrimitive(it) }))
            session.approval?.let { intent ->
                put("approval", buildJsonObject {
                    intent.replaceContactId?.let { put("replace_contact", JsonPrimitive(it)) }
                    intent.replaceRelationshipId?.let { put("replace_relationship", JsonPrimitive(it)) }
                    put("prior", JsonArray(intent.priorRelationshipIds.map { JsonPrimitive(it) }))
                })
            }
        }
        return obj.toString()
    }

    private fun deserializeSession(text: String): PairingSession {
        val element = json.parseToJsonElement(text)
        if (element !is JsonObject) throw IllegalArgumentException("Session JSON must be an object")
        val obj = element

        val id = SessionId(UUID.fromString(requireNotNull(obj["id"]?.jsonPrimitive?.content) { "missing id" }))
        val mode = pairingModeFromString(requireNotNull(obj["mode"]?.jsonPrimitive?.content) { "missing mode" })
        val role = pairingRoleFromString(requireNotNull(obj["role"]?.jsonPrimitive?.content) { "missing role" })
        val stage = pairingStageFromString(requireNotNull(obj["stage"]?.jsonPrimitive?.content) { "missing stage" })
        val expiresAt = obj["expires_at_ms"]?.jsonPrimitive?.content?.toLongOrNull()?.let { Instant.ofEpochMilli(it) }
        val fingerprint = obj["fingerprint"]?.jsonPrimitive?.content
        val source = obj["source"]?.jsonPrimitive?.content?.let { pairingSourceFromString(it) }
        val review = obj["review"]?.jsonPrimitive?.content?.let { ReviewHandle(UUID.fromString(it)) }
        val route = routeFromString(requireNotNull(obj["route"]?.jsonPrimitive?.content) { "missing route" })
        val remoteCompletionKnown = obj["remote_completion_known"]?.jsonPrimitive?.content?.toBoolean() ?: false
        val displayHint = obj["display_hint"]?.jsonPrimitive?.content
        val error = obj["error"]?.jsonObject?.let { errorObj ->
            ChatError(
                code = ErrorCode.valueOf(requireNotNull(errorObj["code"]?.jsonPrimitive?.content) { "missing error code" }),
                retryable = errorObj["retryable"]?.jsonPrimitive?.content?.toBoolean() ?: false,
                nextAction = NextAction.valueOf(requireNotNull(errorObj["next_action"]?.jsonPrimitive?.content) { "missing next action" }),
            )
        }
        val exchangeId = UUID.fromString(requireNotNull(obj["exchange_id"]?.jsonPrimitive?.content) { "missing exchange_id" })
        val invitationId = obj["invitation_id"]?.jsonPrimitive?.content?.let { InvitationId.fromHex(it) }
        val invitationText = obj["invitation_text"]?.jsonPrimitive?.content
        val responseText = obj["response_text"]?.jsonPrimitive?.content
        val localIdentityId = obj["local_identity_id"]?.jsonPrimitive?.content
        val expectedPeerIdentityId = obj["expected_peer_identity_id"]?.jsonPrimitive?.content
        val origin = obj["origin"]?.jsonPrimitive?.content
        val routeGeneration = obj["route_generation"]?.jsonPrimitive?.content?.toLongOrNull()
        val contactUpdatedAtMs = obj["contact_updated_at_ms"]?.jsonPrimitive?.content?.toLongOrNull()
        val wrapperText = obj["wrapper_text"]?.jsonPrimitive?.content
        val offeredEndpoint = obj["offered_endpoint"]?.jsonPrimitive?.content
        val offeredFingerprint = obj["offered_fingerprint"]?.jsonPrimitive?.content
        val linkId = obj["link_id"]?.jsonPrimitive?.content
        val linkOfferCode = obj["link_offer_code"]?.jsonPrimitive?.content
        val linkOfferExpiresAt = obj["link_offer_expires_at"]?.jsonPrimitive?.content?.toLongOrNull()
        val relationshipId = obj["relationship_id"]?.jsonPrimitive?.content?.let { RelationshipId.fromHex(it) }
        val relationshipOwnership = when ((obj["relationship_ownership"] as? JsonPrimitive)?.content) {
            "Owned" -> RelationshipOwnership.Owned
            "Borrowed" -> RelationshipOwnership.Borrowed
            else -> RelationshipOwnership.Unknown
        }
        val replacing = obj["replacing"]?.jsonPrimitive?.content?.toBoolean() ?: false
        val createdAtMs = obj["created_at_ms"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L

        return PairingSession(
            id = id, mode = mode, role = role, stage = stage, expiresAt = expiresAt,
            fingerprint = fingerprint, source = source, review = review, route = route,
            remoteCompletionKnown = remoteCompletionKnown, displayHint = displayHint, error = error,
            exchangeId = exchangeId, invitationId = invitationId, invitationText = invitationText,
            responseText = responseText, localIdentityId = localIdentityId,
            expectedPeerIdentityId = expectedPeerIdentityId, origin = origin,
            routeGeneration = routeGeneration, contactUpdatedAtMs = contactUpdatedAtMs,
            wrapperText = wrapperText, offeredEndpoint = offeredEndpoint, offeredFingerprint = offeredFingerprint,
            linkId = linkId, linkOfferCode = linkOfferCode, linkOfferExpiresAt = linkOfferExpiresAt,
            relationshipId = relationshipId, replacing = replacing, createdAtMs = createdAtMs,
            relationshipOwnership = relationshipOwnership,
            routeAbandoned = obj["route_abandoned"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            localEndpoint = obj["local_endpoint"]?.jsonPrimitive?.content,
            contactId = obj["contact_id"]?.jsonPrimitive?.content,
            contactRouteId = obj["contact_route_id"]?.jsonPrimitive?.content,
            trustMethod = obj["trust_method"]?.jsonPrimitive?.content
                ?.let { name -> TrustMethod.entries.firstOrNull { it.name == name } },
            trustCleanupPending = obj["trust_cleanup_pending"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            linkCleanupPending = obj["link_cleanup_pending"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            redeemAttempted = obj["redeem_attempted"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            baselineLinkIds = obj.strings("baseline_link_ids"),
            linkOwned = obj["link_owned"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            strayLinkIds = obj.strings("stray_link_ids"),
            retainedLinkIds = obj.strings("retained_link_ids"),
            approval = obj["approval"]?.jsonObject?.let { intent ->
                ApprovalIntent(
                    replaceContactId = intent["replace_contact"]?.jsonPrimitive?.content,
                    replaceRelationshipId = intent["replace_relationship"]?.jsonPrimitive?.content,
                    priorRelationshipIds = requireNotNull(intent["prior"]) { "missing prior" }
                        .jsonArray.map { it.jsonPrimitive.content }.toSet(),
                )
            },
        )
    }

    private fun JsonObject.strings(name: String): Set<String> =
        this[name]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet()

    private fun pairingModeToString(m: PairingMode) = when (m) {
        PairingMode.IdentityOnly -> "identity_only"
        PairingMode.Combined -> "combined"
        PairingMode.RouteOnly -> "route_only"
    }
    private fun pairingModeFromString(s: String): PairingMode = when (s) {
        "identity_only" -> PairingMode.IdentityOnly
        "combined" -> PairingMode.Combined
        "route_only" -> PairingMode.RouteOnly
        else -> throw IllegalArgumentException("Invalid mode: $s")
    }

    private fun pairingRoleToString(r: PairingRole) = when (r) {
        PairingRole.Initiator -> "initiator"
        PairingRole.Responder -> "responder"
    }
    private fun pairingRoleFromString(s: String): PairingRole = when (s) {
        "initiator" -> PairingRole.Initiator
        "responder" -> PairingRole.Responder
        else -> throw IllegalArgumentException("Invalid role: $s")
    }

    private fun pairingStageToString(s: PairingStage) = when (s) {
        PairingStage.Invitation -> "invitation"
        PairingStage.Review -> "review"
        PairingStage.Response -> "response"
        PairingStage.IdentityOnly -> "identity_only"
        PairingStage.Paired -> "paired"
        PairingStage.Expired -> "expired"
        PairingStage.Cancelled -> "cancelled"
    }
    private fun pairingStageFromString(s: String): PairingStage = when (s) {
        "invitation" -> PairingStage.Invitation
        "review" -> PairingStage.Review
        "response" -> PairingStage.Response
        "identity_only" -> PairingStage.IdentityOnly
        "paired" -> PairingStage.Paired
        "expired" -> PairingStage.Expired
        "cancelled" -> PairingStage.Cancelled
        else -> throw IllegalArgumentException("Invalid stage: $s")
    }

    private fun pairingSourceToString(s: PairingSource) = when (s) {
        PairingSource.Camera -> "camera"
        PairingSource.Paste -> "paste"
        PairingSource.File -> "file"
    }
    private fun pairingSourceFromString(s: String): PairingSource = when (s) {
        "camera" -> PairingSource.Camera
        "paste" -> PairingSource.Paste
        "file" -> PairingSource.File
        else -> throw IllegalArgumentException("Invalid source: $s")
    }

    private fun routeToString(r: Route) = when (r) {
        Route.Missing -> "missing"
        Route.Pending -> "pending"
        Route.Active -> "active"
        Route.Disconnected -> "disconnected"
        Route.CleanupPending -> "cleanup_pending"
        Route.Revoked -> "revoked"
    }
    private fun routeFromString(s: String): Route = when (s) {
        "missing" -> Route.Missing
        "pending" -> Route.Pending
        "active" -> Route.Active
        "disconnected" -> Route.Disconnected
        "cleanup_pending" -> Route.CleanupPending
        "revoked" -> Route.Revoked
        else -> throw IllegalArgumentException("Invalid route: $s")
    }
}

/** In-memory [PairingSessionStore] for tests that do not require restart persistence. */
class InMemoryPairingSessionStore : PairingSessionStore {
    private val sessions = java.util.concurrent.ConcurrentHashMap<SessionId, PairingSession>()

    override fun save(session: PairingSession) {
        sessions[session.id] = session
    }
    override fun load(sessionId: SessionId): PairingSession? = sessions[sessionId]
    override fun delete(sessionId: SessionId) {
        sessions.remove(sessionId)
    }
    override fun scan(): SessionScan = SessionScan(sessions.values.toList(), emptyList())
    override fun quarantine(rowId: String, relationshipIds: Set<String>, nowMs: Long): QuarantineOutcome =
        if (sessions.keys.any { it.value.toString() == rowId }) QuarantineOutcome.Readable
        else QuarantineOutcome.NotFound
}
