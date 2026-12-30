package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingRole
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.PairingView
import us.voidpoint.arqs.chat.contract.ReviewHandle
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.contacts.ApprovedIdentity
import us.voidpoint.arqs.chat.runtime.contacts.ContactPublisher
import us.voidpoint.arqs.chat.runtime.contacts.Publication
import us.voidpoint.arqs.chat.runtime.contacts.isRouteDisabled
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.core.lifecycle.CleanupJob
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportResult
import kotlin.coroutines.cancellation.CancellationException
import us.voidpoint.arqs.chat.runtime.storage.Trust as StorageTrust
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.e2ee.AcceptedInvitation
import us.voidpoint.arqs.e2ee.CompletedPairing
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.InspectedArtifact
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.InvitationId
import us.voidpoint.arqs.e2ee.OpenResult
import us.voidpoint.arqs.e2ee.ReceiveOutcome
import us.voidpoint.arqs.e2ee.VerifiedMessage
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import us.voidpoint.arqs.e2ee.store.InvitationState
import us.voidpoint.arqs.e2ee.store.RelationshipState
import us.voidpoint.arqs.e2ee.store.Role
import us.voidpoint.arqs.e2ee.store.StoreException
import java.time.Instant
import java.util.UUID

/** Outcome of a pairing operation. */
sealed interface PairingResult {
    data class Ok(val session: PairingSession) : PairingResult
    data class Rejected(val error: ChatError) : PairingResult
}

/** Outcome of publishing the contact and conversation of one approved pairing. */
sealed interface PublicationResult {
    /** [changed] is false when publication had already happened. */
    data class Published(
        val session: PairingSession,
        val contactId: String,
        val conversationId: String,
        val changed: Boolean,
    ) : PublicationResult
    data class Rejected(val error: ChatError) : PublicationResult
}

/** Result of [PairingCoordinator.publishRecovered]. */
data class PublicationRecovery(
    /** Sessions whose identity now has exactly one contact and conversation. */
    val published: List<PublicationResult.Published>,
    /** Approved identities that could not be published; trust is unchanged. */
    val failed: Map<SessionId, ChatError>,
    /** Rows that exist but cannot be read. */
    val unreadable: List<PairingSessionUnreadableException>,
    /** Rows the user set aside with [PairingCoordinator.quarantineSession]. */
    val quarantined: List<QuarantinedSession>,
)

/** An ACTIVE relationship that no contact refers to. Nothing is inferred about who created it. */
data class UnpublishedTrust(
    val relationshipId: String,
    val peerFingerprint: String,
    /** Sessions that recorded an approval for it and can still finish publication. */
    val resumable: List<SessionId>,
)

/** Recorded route generation when a contact had no active route. */
private const val NO_ROUTE_GENERATION = -1L

/** How long an offerer keeps the peer's early traffic for a repair it has not yet completed. */
private const val REPAIR_WINDOW_MS = 7L * 24 * 3600 * 1000

/** A sealed route artifact opened and decoded. Nothing is accepted by opening it. */
private class OpenedRoute(val message: VerifiedMessage, val bytes: ByteArray, val payload: RoutePayload)

private class RouteRefusal(val error: ChatError) : Exception("route artifact refused")

/** Result of [PairingCoordinator.recoverPending]. */
data class PairingRecovery(
    /** Pending sessions that can be resumed or discarded. */
    val sessions: List<PairingSession>,
    /** Sessions left pending because a transient failure prevented checking them. */
    val deferred: List<SessionId>,
    /** Rows that exist but cannot be read. */
    val unreadable: List<PairingSessionUnreadableException>,
    /** Paired identities whose route can still be retried. */
    val routePending: List<PairingSession>,
    /** Withdrawn or abandoned work that [PairingCoordinator.retryCleanup] still has to finish. */
    val cleanupPending: List<PairingSession>,
    /** Rows the user set aside with [PairingCoordinator.quarantineSession]. */
    val quarantined: List<QuarantinedSession>,
    /**
     * Relay links left unrevoked because a set-aside row may own them, for disclosure to the user.
     * A link recorded only inside an unreadable row cannot be listed.
     */
    val retainedLinkIds: Set<String>,
    /**
     * Sessions whose endpoint or server is no longer ours and whose link, if one was made, is
     * unknown and was not revoked, for disclosure to the user.
     */
    val linkMayRemain: List<SessionId> = emptyList(),
)

/**
 * Coordinates the E2EE pairing lifecycle: invitation creation, artifact import, explicit approval,
 * pairing completion, replacement, cancellation, expiry and durable recovery.
 *
 * Identity trust (E2EE relationship) and route state (ARQS link) are tracked separately. Route
 * metadata is never trusted to establish identity. E2EE engine calls are never made inside an open
 * app transaction; session persistence is bracketed in its own Room transactions.
 */
class PairingCoordinator(
    private val chatStore: ChatStore,
    private val e2ee: ChatE2ee,
    /**
     * Protects session rows only; the identity keeps its own protector. Production passes a
     * [us.voidpoint.arqs.chat.runtime.security.PairingSessionKeyProtector].
     */
    private val sessionKeyProtector: KeyProtector,
    private val clock: PairingClock,
    private val origin: String,
    /** Null until the node is enrolled; identity pairing works without it. */
    private val routes: PairingRouteCoordinator? = null,
    /**
     * Route-only repair stays off until an independent security review accepts it. Production
     * composition must not set this before then.
     */
    private val routeOnlyEnabled: Boolean = false,
) {
    init {
        require(routes == null || routes.origin == origin) { "route transport is bound to another origin" }
    }

    /** Serialises local read-modify-write operations on sessions. Never held across network calls. */
    private val lock = Any()
    internal val store: PairingSessionStore = ChatStorePairingSessionStore(chatStore, sessionKeyProtector, clock::nowMillis)
    private val publisher = ContactPublisher(chatStore, clock::nowMillis)
    private val jobs = RoomLifecycleStore(chatStore)
    /** Default invitation lifetime: ten minutes per the pairing specification. */
    private val invitationLifetimeMillis: Long = 10L * 60 * 1000

    // ========================================================================
    // Session lifecycle
    // ========================================================================

    fun startPairing(mode: PairingMode, contactId: String?): PairingResult {
        if (mode == PairingMode.RouteOnly) return startRouteRepair(contactId)
        return try {
            val now = clock.nowMillis()
            val sessionId = SessionId(UUID.randomUUID())
            val review = ReviewHandle(UUID.randomUUID())
            val exchangeId = UUID.randomUUID()

            var invitationText: String? = null
            var invitationId: InvitationId? = null
            var expiresAt: Instant? = null
            var stage = PairingStage.Invitation

            when (mode) {
                PairingMode.IdentityOnly, PairingMode.Combined -> {
                    val created = e2ee.createInvitation(invitationLifetimeMillis)
                    invitationText = created.text()
                    invitationId = created.invitationId
                    expiresAt = Instant.ofEpochMilli(created.expiresAtMillis)
                    if (mode == PairingMode.IdentityOnly) stage = PairingStage.IdentityOnly
                }
                PairingMode.RouteOnly -> error("handled above")
            }

            val session = PairingSession(
                id = sessionId, mode = mode, role = PairingRole.Initiator, stage = stage,
                expiresAt = expiresAt, fingerprint = null, source = null, review = review,
                route = Route.Missing, remoteCompletionKnown = false, displayHint = null,
                error = null, exchangeId = exchangeId, invitationId = invitationId,
                invitationText = invitationText, responseText = null,
                localIdentityId = localIdentityId, expectedPeerIdentityId = null,
                origin = origin, routeGeneration = null, contactUpdatedAtMs = null,
                linkId = null, linkOfferCode = null, linkOfferExpiresAt = null,
                relationshipId = null, replacing = false, createdAtMs = now, accountRef = accountRef(),
            )
            store.save(session)
            PairingResult.Ok(session)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /**
     * Ask the relay for this invitation's single-use link offer. Idempotent once an offer is
     * recorded. Call before [exportPairing] when routing is configured.
     */
    suspend fun prepareRouteOffer(sessionId: SessionId): PairingResult {
        val routes = routes ?: return PairingResult.Rejected(routeUnavailable())
        return try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
            if (session.mode == PairingMode.RouteOnly && !routeOnlyEnabled) {
                return PairingResult.Rejected(unsupportedRouteOnly())
            }
            if (!offersRoute(session)) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "session cannot offer a route"))
            }
            if (session.linkOfferCode != null) return PairingResult.Ok(session)
            if (session.mode == PairingMode.RouteOnly) {
                clearCondemned(session.contactId, routes, remote = null)?.let { return PairingResult.Rejected(it) }
            }
            // The baseline separates links that already existed from any this offer creates.
            val baseline = when (val listed = routes.links()) {
                is TransportResult.Ok -> listed.value.map { it.id.toString() }.toSet()
                is TransportResult.Failed -> return PairingResult.Rejected(transportError(listed.kind))
            }
            val offer = when (val requested = routes.requestOffer()) {
                is TransportResult.Ok -> requested.value
                is TransportResult.Failed -> return PairingResult.Rejected(transportError(requested.kind))
            }
            synchronized(lock) {
                val current = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
                if (!offersRoute(current)) return PairingResult.Rejected(declined())
                if (current.linkOfferCode != null) return PairingResult.Ok(current)
                val updated = current.copy(
                    localEndpoint = routes.localEndpoint.toString(), linkOfferCode = offer.code,
                    // Without a stated expiry the relay's default lifetime applies.
                    linkOfferExpiresAt = offer.expiresAtEpochSeconds
                        ?: (clock.nowMillis() / 1000 + ROUTE_MAX_LIFETIME_SECONDS),
                    baselineLinkIds = baseline, route = Route.Pending, createdAtMs = clock.nowMillis(),
                )
                if (current.mode == PairingMode.RouteOnly) return recordRepairOffer(updated, routes)
                store.save(updated)
                PairingResult.Ok(updated)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    private fun offersRoute(session: PairingSession): Boolean =
        session.role == PairingRole.Initiator && session.mode != PairingMode.IdentityOnly &&
            session.stage == PairingStage.Invitation && !session.isExpired(clock.nowMillis())

    /**
     * Export a pairing session as an `arqschat1:` wrapper so it can be transferred out of band.
     * The initiator exports its invitation and the responder, once approved, its response.
     */
    fun exportPairing(sessionId: SessionId): Admission<PairingBytes> {
        val session = try {
            store.load(sessionId) ?: return Admission.Rejected(notFound())
        } catch (e: PairingSessionUnreadableException) {
            return Admission.Rejected(toChatError(e))
        }
        if (session.stage == PairingStage.Cancelled || session.stage == PairingStage.Expired) {
            return Admission.Rejected(declined())
        }
        if (session.mode == PairingMode.RouteOnly) return exportRepair(session)
        // What was made for another server or account would name this one beside the old endpoint.
        if (session.mode != PairingMode.IdentityOnly && (
                session.origin != origin ||
                    routes != null && session.localEndpoint != null &&
                    session.localEndpoint != routes.localEndpoint.toString()
                )
        ) {
            return Admission.Rejected(wrong(ErrorCode.WrongOrigin, "made for another server account"))
        }
        val initiator = session.role == PairingRole.Initiator
        if (initiator && routes != null && session.mode != PairingMode.IdentityOnly) {
            val expires = session.linkOfferExpiresAt
            if (session.linkOfferCode == null) return Admission.Rejected(routeUnavailable())
            if (expires != null && clock.nowMillis() / 1000 >= expires) return Admission.Rejected(expired())
        }
        val route = if (session.mode == PairingMode.IdentityOnly) null else RouteSection(
            origin = origin,
            endpoint = parseCanonicalUuid(session.localEndpoint),
            fingerprint = session.localIdentityId,
            linkCode = if (initiator) session.linkOfferCode else null,
        )
        // An unverified hint so the other side can say whose code it is reviewing.
        val name = chatStore.installation()?.displayName
        val artifact = if (initiator) {
            PairingArtifact.Invitation(
                exchangeId = session.exchangeId,
                mode = session.mode,
                displayName = name,
                e2eeArtifact = session.invitationText
                    ?: return Admission.Rejected(wrong(ErrorCode.Invalid, "no invitation to export")),
                route = route,
            )
        } else {
            PairingArtifact.Response(
                exchangeId = session.exchangeId,
                reference = session.exchangeId,
                mode = session.mode,
                displayName = name,
                e2eeArtifact = session.responseText
                    ?: return Admission.Rejected(wrong(ErrorCode.Invalid, "no response to export")),
                route = route,
            )
        }
        return encoded(artifact)
    }

    /**
     * The offerer exports its sealed offer while it lasts. The responder has a response only once
     * the link is verified, because the response names it, and may export it again afterwards.
     */
    private fun exportRepair(session: PairingSession): Admission<PairingBytes> {
        if (!routeOnlyEnabled) return Admission.Rejected(unsupportedRouteOnly())
        val initiator = session.role == PairingRole.Initiator
        if (!initiator && session.stage != PairingStage.Paired) {
            return Admission.Rejected(wrong(ErrorCode.VerificationRequired, "approval required"))
        }
        if (initiator && session.isExpired(clock.nowMillis())) return Admission.Rejected(expired())
        val envelope = session.sealedEnvelope
        if (envelope == null || (!initiator && session.route != Route.Active)) {
            return Admission.Rejected(routeUnavailable())
        }
        return encoded(
            if (initiator) {
                PairingArtifact.Invitation(
                    session.exchangeId, session.mode, null, null, null, sealedEnvelope = envelope,
                )
            } else {
                PairingArtifact.Response(
                    session.exchangeId, session.exchangeId, session.mode, null, null, null,
                    sealedEnvelope = envelope,
                )
            },
        )
    }

    private fun encoded(artifact: PairingArtifact): Admission<PairingBytes> = try {
        Admission.Accepted(PairingBytes(PairingArtifactCodec().encode(artifact).toByteArray(Charsets.UTF_8)))
    } catch (e: Exception) {
        Admission.Rejected(wrong(ErrorCode.Invalid, "encode failed"))
    }

    /**
     * Import an inbound pairing artifact (camera/paste/file). Parses and re-inspects the artifact,
     * binds origin/identity/exchange/mode, and creates a review session. Does not establish trust.
     */
    fun importPairing(input: PairingBytes, source: PairingSource): PairingResult = synchronized(lock) {
        try {
            val text = String(input.copyBytes(), Charsets.UTF_8)
            val artifact = PairingArtifactCodec().decode(text)
            if (artifact.mode == PairingMode.RouteOnly) {
                if (!routeOnlyEnabled) return PairingResult.Rejected(unsupportedRouteOnly())
                return importRouteOnly(artifact, text, source)
            }
            if (artifact.mode == PairingMode.IdentityOnly && routeOf(artifact) != null) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "identity-only artifact cannot contain route data"))
            }

            val now = clock.nowMillis()
            existingImport(text, now)?.let { return it }
            val initiation = if (artifact is PairingArtifact.Response) {
                val reference = artifact.reference
                    ?: return PairingResult.Rejected(mismatch())
                if (artifact.exchangeId != reference || artifact.route?.linkCode != null) {
                    return PairingResult.Rejected(mismatch())
                }
                val scan = store.scan()
                val matches = scan.sessions.filter { it.isPending() }.filter {
                    it.role == PairingRole.Initiator &&
                        it.mode == artifact.mode &&
                        it.exchangeId == reference &&
                        it.invitationId != null
                }
                if (matches.size != 1) {
                    // The matching exchange may be in a row that cannot be read right now.
                    val hidden = scan.unreadable.firstOrNull()
                    if (matches.isEmpty() && hidden != null) return PairingResult.Rejected(toChatError(hidden))
                    // Tell the user why an invitation they made can no longer be answered.
                    val ended = scan.sessions.filter {
                        it.role == PairingRole.Initiator && it.exchangeId == reference
                    }
                    if (ended.any { it.stage == PairingStage.Cancelled }) return PairingResult.Rejected(declined())
                    if (ended.any { it.stage == PairingStage.Expired }) return PairingResult.Rejected(expired())
                    return PairingResult.Rejected(mismatch())
                }
                val pending = matches.single()
                // A recorded approval must be finished with the artifact it was made for.
                if (committedRelationship(pending) != null) return PairingResult.Rejected(mismatch())
                if (pending.isExpired(now)) {
                    expire(pending, now)
                    return PairingResult.Rejected(expired())
                }
                if (pending.localIdentityId != localIdentityId || pending.origin != this.origin) {
                    return PairingResult.Rejected(mismatch())
                }
                pending
            } else {
                null
            }

            // Re-inspect via the pinned E2EE engine: validates signature, context, expiry.
            val inspected = e2ee.inspectArtifact(artifact.e2eeArtifactText())
            if (
                artifact is PairingArtifact.Invitation && inspected !is InspectedInvitation ||
                artifact is PairingArtifact.Response && inspected !is InspectedResponse
            ) {
                return PairingResult.Rejected(mismatch())
            }
            val peerIdentityId = inspected.peerIdentityId.toHex()
            if (routeOf(artifact)?.fingerprint?.let { it != peerIdentityId } == true) {
                return PairingResult.Rejected(mismatch())
            }
            if (answersAnotherInvitation(initiation, inspected)) return PairingResult.Rejected(mismatch())
            if (isBlockedPeer(peerIdentityId)) {
                return PairingResult.Rejected(wrong(ErrorCode.Blocked, "peer is blocked"))
            }

            // Self-pairing is rejected.
            if (peerIdentityId == localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self pairing is not allowed"))
            }

            if (routes != null && routeOf(artifact)?.endpoint == routes.localEndpoint) {
                return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self route is not allowed"))
            }

            // Wrong-origin rejection: combined/route_only artifacts must name the configured origin.
            when (artifact.mode) {
                PairingMode.IdentityOnly -> { /* no route/origin binding for identity-only */ }
                PairingMode.Combined, PairingMode.RouteOnly -> {
                    val artifactOrigin = routeOf(artifact)?.origin
                    if (artifactOrigin == null || artifactOrigin != this.origin) {
                        return PairingResult.Rejected(
                            wrong(ErrorCode.WrongOrigin, "artifact origin does not match configured origin")
                        )
                    }
                }
            }

            val review = ReviewHandle(UUID.randomUUID())
            val stage = when (artifact) {
                is PairingArtifact.Invitation -> PairingStage.Review
                is PairingArtifact.Response -> PairingStage.Response
            }

            val session = when (artifact) {
                is PairingArtifact.Invitation -> PairingSession(
                    id = SessionId(UUID.randomUUID()), mode = artifact.mode, role = PairingRole.Responder, stage = stage,
                    // The wrapper carries no expiry and the E2EE engine only enforces it on the
                    // initiator, so bound the responder's review window locally.
                    expiresAt = Instant.ofEpochMilli(now + invitationLifetimeMillis),
                    fingerprint = peerIdentityId, source = source, review = review, route = Route.Missing,
                    remoteCompletionKnown = false, displayHint = displayNameOf(artifact),
                    error = null, exchangeId = artifact.exchangeId,
                    invitationId = null,
                    invitationText = artifact.e2eeArtifactText(),
                    responseText = null,
                    localIdentityId = localIdentityId, expectedPeerIdentityId = peerIdentityId,
                    origin = this.origin,
                    routeGeneration = null, contactUpdatedAtMs = null,
                    linkId = null, linkOfferCode = routeOf(artifact)?.linkCode, linkOfferExpiresAt = null,
                    relationshipId = null, replacing = false, createdAtMs = now,
                    wrapperText = text,
                    offeredEndpoint = routeOf(artifact)?.endpoint?.toString(),
                    offeredFingerprint = routeOf(artifact)?.fingerprint,
                    accountRef = accountRef(),
                )
                is PairingArtifact.Response -> requireNotNull(initiation).copy(
                    stage = stage,
                    fingerprint = peerIdentityId,
                    source = source,
                    review = review,
                    displayHint = displayNameOf(artifact),
                    error = null,
                    expectedPeerIdentityId = peerIdentityId,
                    responseText = artifact.e2eeArtifactText(),
                    createdAtMs = now,
                    wrapperText = text,
                    offeredEndpoint = routeOf(artifact)?.endpoint?.toString(),
                    offeredFingerprint = routeOf(artifact)?.fingerprint,
                )
            }
            store.save(session)
            PairingResult.Ok(session)
        } catch (e: RouteRefusal) {
            PairingResult.Rejected(e.error)
        } catch (e: PairingArtifactException) {
            PairingResult.Rejected(wrong(ErrorCode.Invalid, e.message ?: "invalid pairing artifact"))
        } catch (e: E2eeException) {
            PairingResult.Rejected(toChatError(e))
        } catch (e: Exception) {
            PairingResult.Rejected(wrong(ErrorCode.Invalid, e.message ?: "import failed"))
        }
    }

    /**
     * The wrapper's exchange reference is unsigned and picks the session; the response itself names
     * the invitation it answers, which must be that session's own.
     */
    private fun answersAnotherInvitation(session: PairingSession?, inspected: InspectedArtifact): Boolean {
        val own = session?.invitationId ?: return false
        return inspected is InspectedResponse && inspected.invitationId.toHex() != own.toHex()
    }

    /**
     * An exact re-import of an artifact already under review returns that session unchanged. A
     * declined or cancelled artifact may be imported again; an expired one stays expired.
     */
    private fun existingImport(text: String, now: Long): PairingResult? {
        val same = store.scan().sessions.filter { it.wrapperText == text }
        same.firstOrNull { it.stage == PairingStage.Expired }?.let { return PairingResult.Rejected(expired()) }
        val open = same.firstOrNull { it.stage != PairingStage.Cancelled } ?: return null
        if (open.isPending() && open.isExpired(now) && !isCommitted(open)) {
            expire(open, now)
            return PairingResult.Rejected(expired())
        }
        return PairingResult.Ok(open)
    }

    /**
     * Explicit approval at the review stage. The user's one confirmation says they trust the
     * reviewed fingerprint; importing never does. Re-inspects the artifact (never trusts a cached
     * parse) and re-binds the exact wrapper offer. The approval is recorded durably before the E2EE
     * engine acts on it. The engine commits independently of the app store, so a failed completion
     * record is never compensated by revocation: repeating the approval recognises the committed
     * relationship and finishes the record. [replace] optionally names an existing contact to
     * replace (explicit replacement).
     */
    fun approvePairing(sessionId: SessionId, review: ReviewHandle, replace: ContactId?): PairingResult =
        approve(sessionId, review, replace, replaceUnpublished = null)

    /**
     * Explicit replacement of trust that no contact refers to (see [unpublishedTrust]): the user
     * approves this artifact and names the relationship it supersedes. The relationship must be
     * with the reviewed peer. Declining or cancelling the session instead leaves it unchanged.
     */
    fun approveReplacingUnpublished(sessionId: SessionId, review: ReviewHandle, relationshipId: String): PairingResult =
        approve(sessionId, review, null, relationshipId)

    private fun approve(
        sessionId: SessionId,
        review: ReviewHandle,
        replace: ContactId?,
        replaceUnpublished: String?,
    ): PairingResult = synchronized(lock) {
        try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())

            if (session.review != review) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "review handle does not match session"))
            }
            if (!session.isPending()) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "session is not in a reviewable stage"))
            }
            // An earlier approval may already be committed. Expiry limits new decisions only.
            val committed = committedRelationship(session)
            if (committed == null && session.approvalMessageId == null && session.isExpired(clock.nowMillis())) {
                return PairingResult.Rejected(expired())
            }
            if (session.localIdentityId != localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.SetupRequired, "local identity changed during pairing"))
            }

            if (session.mode == PairingMode.RouteOnly) {
                if (replaceUnpublished != null) return PairingResult.Rejected(mismatch())
                return approveRouteOnly(session, replace)
            }

            // Re-inspect at approval: never trust a previously parsed label. The stored artifact
            // text is the raw E2EE artifact; re-inspect it directly (it is signed by the engine).
            val artifactText = when (session.role) {
                PairingRole.Responder -> session.invitationText
                PairingRole.Initiator -> session.responseText
            } ?: return PairingResult.Rejected(wrong(ErrorCode.Invalid, "no artifact to approve"))

            val inspected = try {
                e2ee.inspectArtifact(artifactText)
            } catch (e: Exception) {
                return PairingResult.Rejected(toChatError(e))
            }

            // Exact binding checks (bound at import; re-verified against the re-inspected artifact).
            val peerIdentityId = inspected.peerIdentityId.toHex()
            if (peerIdentityId != session.expectedPeerIdentityId || answersAnotherInvitation(session, inspected)) {
                return PairingResult.Rejected(mismatch())
            }
            if (isBlockedPeer(peerIdentityId)) {
                return PairingResult.Rejected(wrong(ErrorCode.Blocked, "peer is blocked"))
            }
            if (session.origin != null && session.origin != this.origin) {
                return PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "origin binding changed"))
            }

            // Re-bind the exact wrapper offer: exchange/mode/origin/endpoints/link/generation
            // must match what was bound at import.
            val rebind = rebindWrapper(session)
            if (rebind != null) {
                return rebind
            }

            // Explicit replacement of an existing relationship. Once committed, the recorded choice
            // is authoritative and cannot be changed.
            val replaceContactId = replace?.value?.toString()
            val intent = if (committed != null) {
                val recorded = requireNotNull(session.approval)
                if (recorded.replaceContactId != replaceContactId ||
                    replaceUnpublished != null && recorded.replaceRelationshipId != replaceUnpublished
                ) {
                    return PairingResult.Rejected(wrong(ErrorCode.ReplacementRequired, "approval was already committed"))
                }
                recorded
            } else {
                val replaced = if (replaceUnpublished != null) {
                    transientlyUnreadable()?.let { return PairingResult.Rejected(toChatError(it)) }
                    val named = e2ee.relationships().any {
                        it.state == RelationshipState.ACTIVE &&
                            it.relationshipId.toHex() == replaceUnpublished &&
                            it.peerIdentityId.toHex() == peerIdentityId
                    }
                    if (!named || publisher.isReferenced(replaceUnpublished)) {
                        return PairingResult.Rejected(mismatch())
                    }
                    replaceUnpublished
                } else if (replaceContactId != null) {
                    // A peer that already has a contact keeps it; another choice cannot be honoured.
                    val own = chatStore.installationDao().contactByActiveIdentity(peerIdentityId)
                    if (own != null && own.id != replaceContactId) return PairingResult.Rejected(mismatch())
                    chatStore.installationDao().contact(replaceContactId)?.relationshipId
                        ?: return PairingResult.Rejected(notFound())
                } else null
                ApprovalIntent(
                    replaceContactId = replaceContactId,
                    replaceRelationshipId = replaced,
                    priorRelationshipIds = e2ee.relationships().map { it.relationshipId.toHex() }.toSet(),
                )
            }
            val approval = if (intent.replaceRelationshipId != null) {
                PairingApproval.replacing(inspected.peerIdentityId, RelationshipId.fromHex(intent.replaceRelationshipId))
            } else {
                PairingApproval.of(inspected.peerIdentityId)
            }

            // Record the decision first. If this fails the engine is never called.
            val recording = session.copy(approval = intent, createdAtMs = clock.nowMillis())
            store.save(recording)

            // Exact retries return the engine's existing result, so this is safe to repeat.
            if (isBlockedPeer(peerIdentityId)) {
                return PairingResult.Rejected(wrong(ErrorCode.Blocked, "peer is blocked"))
            }
            val relationshipId: RelationshipId
            var responseText = session.responseText
            var remoteCompletionKnown = false
            try {
                when (session.role) {
                    PairingRole.Responder -> {
                        if (inspected !is InspectedInvitation) {
                            return PairingResult.Rejected(mismatch())
                        }
                        val accepted = e2ee.acceptInvitation(inspected, approval)
                        relationshipId = accepted.relationshipId
                        responseText = accepted.responseText()
                    }
                    PairingRole.Initiator -> {
                        if (inspected !is InspectedResponse) {
                            return PairingResult.Rejected(mismatch())
                        }
                        relationshipId = e2ee.completePairing(inspected, approval).relationshipId
                        // A signed response is evidence that the peer accepted.
                        remoteCompletionKnown = true
                    }
                }
            } catch (e: E2eeException) {
                // A definite refusal committed nothing, so the intent must not linger.
                val uncertain = e.category == ErrorCategory.STORAGE_FAILURE ||
                    e.category == ErrorCategory.KEY_UNAVAILABLE
                if (committed == null && !uncertain) {
                    runCatching { store.save(recording.copy(approval = null)) }
                }
                // Trust with this peer already exists, so only an explicit replacement can proceed.
                if (e.category == ErrorCategory.PAIRING_CONFLICT && intent.replaceRelationshipId == null &&
                    activeRelationshipWith(peerIdentityId)
                ) {
                    return PairingResult.Rejected(
                        wrong(ErrorCode.ReplacementRequired, "peer is already trusted"),
                    )
                }
                throw e
            }

            val updated = recording.copy(
                stage = PairingStage.Paired,
                relationshipId = relationshipId,
                relationshipOwnership = ownershipOf(recording, relationshipId),
                responseText = responseText,
                localEndpoint = session.localEndpoint
                    ?: routes?.localEndpoint?.toString()?.takeIf { session.mode != PairingMode.IdentityOnly },
                route = if (session.mode == PairingMode.IdentityOnly) Route.Missing else Route.Pending,
                remoteCompletionKnown = remoteCompletionKnown,
                error = null,
                replacing = intent.replaceRelationshipId != null,
                createdAtMs = clock.nowMillis(),
                // Success is claimed only once the peer is heard over this relationship.
                peerConfirmation = PeerConfirmation.Awaited.takeIf { session.mode == PairingMode.Combined },
            )
            store.save(updated)
            nothingAwaited.clear()
            PairingResult.Ok(updated)
        } catch (e: RouteRefusal) {
            PairingResult.Rejected(e.error)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /** An approval that was recorded and may have been acted on, so expiry no longer applies. */
    private fun isCommitted(session: PairingSession): Boolean =
        session.approvalMessageId != null || committedRelationship(session) != null

    /**
     * The ACTIVE relationship an already recorded approval produced, or null when the engine has
     * not committed it. Read-only; engine failures propagate so callers never guess.
     */
    private fun committedRelationship(session: PairingSession): RelationshipId? {
        val intent = session.approval ?: return null
        session.relationshipId?.let { return it }
        // A relationship another session has recorded is that session's result, not this one's.
        val claimed = store.scan().sessions.filter { it.id != session.id }.mapNotNull { it.relationshipId }.toSet()
        val active = e2ee.relationships().filter { it.state == RelationshipState.ACTIVE }
        return when (session.role) {
            PairingRole.Initiator -> {
                val invitationId = session.invitationId ?: return null
                val consumed = e2ee.listInvitations().firstOrNull {
                    it.invitationId.toHex() == invitationId.toHex() && it.state == InvitationState.CONSUMED
                }?.relationshipId ?: return null
                active.firstOrNull { it.relationshipId == consumed }?.relationshipId
            }
            PairingRole.Responder -> active.firstOrNull {
                it.role == Role.RESPONDER &&
                    it.peerIdentityId.toHex() == session.expectedPeerIdentityId &&
                    it.relationshipId.toHex() !in intent.priorRelationshipIds &&
                    it.relationshipId !in claimed
            }?.relationshipId
        }
    }

    private fun activeRelationshipWith(peerIdentityId: String): Boolean = e2ee.relationships().any {
        it.state == RelationshipState.ACTIVE && it.peerIdentityId.toHex() == peerIdentityId
    }

    /**
     * A session owns a relationship only if it did not exist when the approval was recorded and no
     * other session refers to it. Ownership is what permits revocation on discard.
     */
    private fun ownershipOf(session: PairingSession, relationshipId: RelationshipId): RelationshipOwnership {
        val existed = relationshipId.toHex() in requireNotNull(session.approval).priorRelationshipIds
        val scan = store.scan()
        // A responder cannot tell which of several unfinished approvals produced a relationship.
        val contested = session.role == PairingRole.Responder && scan.sessions.any {
            it.id != session.id && it.role == PairingRole.Responder &&
                it.relationshipId == null && it.approval != null &&
                it.expectedPeerIdentityId == session.expectedPeerIdentityId
        }
        val shared = contested || scan.unreadable.isNotEmpty() ||
            scan.quarantineContests(relationshipId) ||
            scan.sessions.any { it.id != session.id && it.relationshipId == relationshipId }
        return if (existed || shared) RelationshipOwnership.Unknown else RelationshipOwnership.Owned
    }

    private fun SessionScan.quarantineContests(relationshipId: RelationshipId): Boolean =
        quarantined.any { relationshipId.toHex() in it.contestedRelationshipIds }

    private fun isBlockedPeer(peerIdentityId: String): Boolean = publisher.isBlocked(peerIdentityId)

    private fun relationshipIsPublished(session: PairingSession, relationshipId: RelationshipId): Boolean {
        val peerIdentityId = session.expectedPeerIdentityId ?: return false
        val contact = chatStore.installationDao().activeContacts().firstOrNull {
            it.identityId == peerIdentityId || it.activeIdentityId == peerIdentityId
        } ?: return false
        return contact.relationshipId == relationshipId.toHex() ||
            chatStore.transportDao().activeRoute(contact.id) != null
    }

    /**
     * Re-bind the exact wrapper offer retained at import. Every parsed field must agree with the
     * value bound in the session, and the embedded E2EE artifact must be the exact text that is
     * about to be accepted. Missing evidence fails closed. Returns null when the binding holds.
     */
    private fun rebindWrapper(session: PairingSession): PairingResult? {
        val wrapper = session.wrapperText ?: return PairingResult.Rejected(mismatch())
        val reparsed = try {
            PairingArtifactCodec().decode(wrapper)
        } catch (e: PairingArtifactException) {
            return PairingResult.Rejected(mismatch())
        }
        val route = reparsed.route
        if (route?.origin != null && route.origin != this.origin) {
            return PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "origin binding changed"))
        }
        val responder = session.role == PairingRole.Responder
        val kindMatches = if (responder) {
            reparsed is PairingArtifact.Invitation
        } else {
            reparsed is PairingArtifact.Response && reparsed.reference == session.exchangeId
        }
        val boundArtifact = if (responder) session.invitationText else session.responseText
        val routeMatches = if (session.mode == PairingMode.IdentityOnly) {
            route == null
        } else {
            route != null &&
                route.origin == session.origin &&
                route.endpoint?.toString() == session.offeredEndpoint &&
                route.fingerprint == session.offeredFingerprint &&
                (route.fingerprint == null || route.fingerprint == session.expectedPeerIdentityId) &&
                route.linkCode == if (responder) session.linkOfferCode else null
        }
        val bound = kindMatches && routeMatches &&
            reparsed.exchangeId == session.exchangeId &&
            reparsed.mode == session.mode &&
            reparsed.displayName == session.displayHint &&
            reparsed.e2eeArtifact == boundArtifact
        return if (bound) null else PairingResult.Rejected(mismatch())
    }

    /**
     * Decline an inbound pairing before approval: no trust and no route are created.
     * Unreadable state is returned as a rejection, not treated as absent.
     */
    fun declinePairing(sessionId: SessionId): PairingResult = withdraw(sessionId, completedAllowed = false)

    /** Cancel a locally initiated pairing so that no response can be accepted for it. */
    fun cancelPairing(sessionId: SessionId): PairingResult = withdraw(sessionId, completedAllowed = false)

    /**
     * Discard an incomplete pairing, including a paired identity whose route never completed.
     * Only a relationship this session created is revoked; borrowed and ambiguous trust stays.
     * A relationship referenced by a published contact or active route cannot be discarded.
     */
    fun discardPending(sessionId: SessionId): PairingResult = withdraw(sessionId, completedAllowed = true)

    /**
     * Records the withdrawal first, then releases local trust state. Remote link revocation is
     * left to [retryCleanup].
     */
    private fun withdraw(
        sessionId: SessionId,
        completedAllowed: Boolean,
        keepsOrphan: Boolean = false,
    ): PairingResult = synchronized(lock) {
        try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
            if (session.stage == PairingStage.Cancelled) return finishTrustCleanup(session)
            val completed = session.stage == PairingStage.Paired
            if (completed && (!completedAllowed || session.route == Route.Active)) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "pairing is already complete"))
            }
            val committed = if (session.relationshipId == null) committedRelationship(session) else null
            val relationshipId = session.relationshipId ?: committed
            if (session.mode != PairingMode.RouteOnly && relationshipId != null &&
                relationshipIsPublished(session, relationshipId)
            ) {
                return PairingResult.Rejected(
                    wrong(ErrorCode.Invalid, "published relationship cannot be discarded"),
                )
            }
            val ownership = committed?.let { ownershipOf(session, it) } ?: session.relationshipOwnership
            val revoke = session.mode != PairingMode.RouteOnly && ownership == RelationshipOwnership.Owned &&
                relationshipId != null
            val links = mayHaveLink(session)
            val withdrawn = session.copy(
                stage = PairingStage.Cancelled, error = declined(), createdAtMs = clock.nowMillis(),
                relationshipId = relationshipId,
                relationshipOwnership = if (revoke) ownership else RelationshipOwnership.Unknown,
                trustCleanupPending = revoke || session.invitationId != null,
                linkCleanupPending = links,
                route = if (links) Route.CleanupPending else Route.Missing, keepsOrphan = keepsOrphan,
            )
            store.save(withdrawn)
            finishTrustCleanup(withdrawn)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /** Expiry records any link this exchange may have caused, as withdrawal does. */
    private fun expire(session: PairingSession, now: Long) {
        val links = mayHaveLink(session)
        store.save(session.copy(
            stage = PairingStage.Expired, error = expired(), createdAtMs = now,
            linkCleanupPending = links, route = if (links) Route.CleanupPending else session.route,
            // An unimported response leaves its link for the next repair.
            keepsOrphan = session.mode == PairingMode.RouteOnly,
        ))
    }

    /** Whether this session could have caused a link: any offer of its own can be redeemed. */
    private fun mayHaveLink(session: PairingSession): Boolean =
        session.linkOwned || session.redeemAttempted || session.linkCleanupPending ||
            (session.role == PairingRole.Initiator && session.linkOfferCode != null)

    /** Idempotently cancels the invitation and revokes only unreferenced, session-owned trust. */
    private fun finishTrustCleanup(session: PairingSession): PairingResult {
        if (!session.trustCleanupPending) return PairingResult.Ok(session)
        return try {
            session.invitationId?.let { invitationId ->
                try {
                    e2ee.cancelInvitation(invitationId)
                } catch (e: E2eeException) {
                    // Already unable to accept a response.
                    if (e.category !in setOf(
                            ErrorCategory.PAIRING_ALREADY_USED, ErrorCategory.PAIRING_EXPIRED,
                            ErrorCategory.UNKNOWN_INVITATION,
                        )
                    ) throw e
                }
            }
            val published = session.mode != PairingMode.RouteOnly && session.relationshipId?.let {
                relationshipIsPublished(session, it)
            } == true
            val owned = session.mode != PairingMode.RouteOnly &&
                session.relationshipOwnership == RelationshipOwnership.Owned
            // A quarantined row may also claim this trust, so only the user may end it.
            val contested = owned && session.relationshipId?.let { store.scan().quarantineContests(it) } == true
            val revokeRelationship = owned && !published && !contested
            if (revokeRelationship) session.relationshipId?.let { e2ee.revokeRelationship(it) }
            val released = session.copy(
                trustCleanupPending = false,
                relationshipId = session.relationshipId.takeUnless { revokeRelationship },
                relationshipOwnership = if (revokeRelationship || published || contested) {
                    RelationshipOwnership.Unknown
                } else {
                    session.relationshipOwnership
                },
            )
            store.save(released)
            PairingResult.Ok(released)
        } catch (e: Exception) {
            PairingResult.Rejected(cleanupPending())
        }
    }

    /**
     * Keep the identity without establishing a route. For a paired session with an incomplete
     * route this abandons route retries and leaves trust untouched.
     */
    fun keepIdentityOnly(sessionId: SessionId): PairingResult = synchronized(lock) {
        try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
            val updated = if (session.mode != PairingMode.RouteOnly && session.needsRoute()) {
                val links = mayHaveLink(session)
                session.copy(
                    route = if (links) Route.CleanupPending else Route.Missing, routeAbandoned = true,
                    linkCleanupPending = links, createdAtMs = clock.nowMillis(),
                )
            } else if (session.mode == PairingMode.IdentityOnly && session.isPending()) {
                session.copy(stage = PairingStage.IdentityOnly, createdAtMs = clock.nowMillis())
            } else {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "nothing to keep without a route"))
            }
            store.save(updated)
            PairingResult.Ok(updated)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /** Contact and route rows as they were when a route operation began. */
    private data class RouteSnapshot(
        val contactId: String?,
        val contactUpdatedAtMs: Long?,
        /** The active route row, if any. */
        val routeId: String?,
        /** Highest generation the contact ever had, counting retired rows. */
        val routeGeneration: Long?,
    )

    private fun routeSnapshot(session: PairingSession): RouteSnapshot {
        val contact = session.expectedPeerIdentityId
            ?.let { chatStore.installationDao().contactByActiveIdentity(it) }
        val route = contact?.let { chatStore.transportDao().activeRoute(it.id) }
        return RouteSnapshot(contact?.id, contact?.updatedAtMs, route?.id, contact?.let { lastGeneration(it.id) })
    }

    private fun accountRef(): String? = chatStore.transportDao().activeServer()?.credentialRef

    /** The recorded server account, if it is the one this coordinator's client acts for. */
    private fun clientAccount(routes: PairingRouteCoordinator): ServerEntity? =
        chatStore.transportDao().activeServer()?.takeIf {
            it.enrollmentState == ServerState.Active && it.origin == origin &&
                it.defaultEndpoint == routes.localEndpoint.toString()
        }

    /**
     * Whether the server or account [session] was made under has since been replaced. False while
     * none is recorded, which says nothing yet.
     */
    private fun accountReplaced(session: PairingSession): Boolean {
        val server = chatStore.transportDao().activeServer() ?: return false
        return session.accountRef != null && session.accountRef != server.credentialRef ||
            session.origin != server.origin ||
            session.localEndpoint != null && server.defaultEndpoint != null &&
            session.localEndpoint != server.defaultEndpoint
    }

    /** The server, account and endpoint are still the ones a call began with. */
    private fun sameAccount(account: ServerEntity, routes: PairingRouteCoordinator): Boolean =
        clientAccount(routes).let { it?.id == account.id && it.credentialRef == account.credentialRef }

    private fun lastGeneration(contactId: String): Long? =
        chatStore.transportDao().latestRouteGeneration(contactId)

    /** Links the application has retired. They await revocation and must not be adopted again. */
    private fun retiredLinkIds(): Set<UUID> =
        chatStore.transportDao().retiredRouteLinkIds().mapNotNull(::parseCanonicalUuid).toSet()

    private fun hasRouteRow(linkId: String, activeOnly: Boolean): Boolean =
        if (activeOnly) chatStore.transportDao().hasActiveRouteRow(linkId)
        else chatStore.transportDao().hasRouteRow(linkId)

    /**
     * A published contact must still be this exact verified, unblocked relationship, and the user
     * must not have disabled it. The disable is checked here because it may not yet have reached
     * this session.
     */
    private fun contactPermitsRoute(session: PairingSession): Boolean {
        val contact = session.expectedPeerIdentityId
            ?.let { chatStore.installationDao().contactByActiveIdentity(it) } ?: return false
        val relationshipId = contact.relationshipId
        return !contact.blocked && contact.trust == StorageTrust.Verified &&
            relationshipId != null && relationshipId == session.relationshipId?.toHex() &&
            (session.mode == PairingMode.RouteOnly || !chatStore.isRouteDisabled(contact.id, relationshipId))
    }

    private fun relationshipActive(session: PairingSession): Boolean =
        e2ee.relationships().any {
            it.relationshipId == session.relationshipId && it.state == RelationshipState.ACTIVE &&
                it.peerIdentityId.toHex() == session.expectedPeerIdentityId
        }

    /**
     * Establish or confirm the route of an approved pairing. The responder redeems the offered code
     * after listing; the initiator only verifies. An unconfirmed link leaves the route pending.
     * The result is promoted only if the session, contact and route rows are unchanged since this
     * call began. Trust is never created or altered here.
     */
    suspend fun retryPairingRoute(sessionId: SessionId): PairingResult = try {
        progressRoute(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RouteRefusal) {
        PairingResult.Rejected(e.error)
    } catch (e: Exception) {
        PairingResult.Rejected(toChatError(e))
    }

    private suspend fun progressRoute(sessionId: SessionId): PairingResult {
        val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        if (session.mode == PairingMode.RouteOnly && !routeOnlyEnabled) {
            return PairingResult.Rejected(unsupportedRouteOnly())
        }
        if (!session.needsRoute()) {
            return PairingResult.Rejected(wrong(ErrorCode.Invalid, "session has no route to retry"))
        }
        // The contact and conversation exist before any route work, so the route row has an owner
        // and publication cannot invalidate this call's snapshot.
        if (session.mode != PairingMode.RouteOnly) {
            if (!relationshipActive(session)) return PairingResult.Rejected(staleRoute())
            val publication = publishContact(sessionId)
            if (publication is PublicationResult.Rejected) return PairingResult.Rejected(publication.error)
        }
        val routes = routes ?: return PairingResult.Rejected(routeUnavailable())
        // A route is only made on the account the pairing began under. Giving it up is what a
        // server change does; this covers a pairing that change could not reach.
        if (session.mode != PairingMode.RouteOnly && accountReplaced(session)) {
            keepIdentityOnly(sessionId)
            return PairingResult.Rejected(staleRoute())
        }
        if (session.origin != origin) {
            return PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "origin binding changed"))
        }
        val local = session.localEndpoint
        if (local != null && local != routes.localEndpoint.toString()) {
            return PairingResult.Rejected(staleRoute())
        }
        val remote = parseCanonicalUuid(session.offeredEndpoint)
            ?: return PairingResult.Rejected(routeUnavailable())
        if (remote == routes.localEndpoint) return PairingResult.Rejected(mismatch())
        val account = clientAccount(routes) ?: return PairingResult.Rejected(staleRoute())
        val snapshot = routeSnapshot(session)
        if (!relationshipActive(session) || !contactPermitsRoute(session) || !repairCurrent(session, snapshot)) {
            return PairingResult.Rejected(staleRoute())
        }
        // A route-only offerer accepts only the link its authenticated response named.
        val pinned = parseCanonicalUuid(session.expectedLinkId ?: session.linkId)
        val code = session.linkOfferCode
        if (session.mode == PairingMode.RouteOnly && session.role == PairingRole.Responder) {
            clearCondemned(session.contactId, routes, remote)?.let { return PairingResult.Rejected(it) }
        }
        val retired = retiredLinkIds()
        val check = if (session.role == PairingRole.Responder && code != null) {
            routes.redeem(code, remote, retired) {
                // Durably note the redemption before sending it, unless the session was withdrawn.
                synchronized(lock) {
                    val current = store.load(sessionId)
                    // Listing took time: the permission to redeem is checked again.
                    if (current == null || !current.needsRoute() || !sameAccount(account, routes)) false else {
                        store.save(current.copy(
                            redeemAttempted = true, localEndpoint = routes.localEndpoint.toString(),
                        ))
                        true
                    }
                }
            }
        } else {
            routes.verify(remote, pinned, retired)
        }
        if (withdrawnDuringCall(sessionId, check)) {
            // On the same account the session's own cleanup removes it; on a replaced one it cannot.
            if (check is RouteCheck.Verified && !sameAccount(account, routes)) {
                condemn(sessionId, snapshot.contactId, account, routes, remote, check)
            }
            retryCleanup(sessionId)
            return PairingResult.Rejected(staleRoute())
        }
        return when (check) {
            is RouteCheck.Verified -> {
                val response = if (session.mode == PairingMode.RouteOnly && session.role == PairingRole.Responder) {
                    sealResponse(session, routes.localEndpoint, remote, check.link.id)
                } else null
                promote(sessionId, session, account, snapshot, check, remote, response)
            }
            RouteCheck.NotLinked -> routePending(sessionId)
            RouteCheck.Ambiguous -> PairingResult.Rejected(mismatch())
            is RouteCheck.Mismatched -> {
                recordStray(sessionId, check.strayLinkId)
                retryCleanup(sessionId)
                PairingResult.Rejected(mismatch())
            }
            is RouteCheck.Failed -> PairingResult.Rejected(transportError(check.failure))
        }
    }

    private fun routePending(sessionId: SessionId): PairingResult = synchronized(lock) {
        val current = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        if (!current.needsRoute()) return PairingResult.Rejected(declined())
        val updated = current.copy(route = Route.Pending, createdAtMs = clock.nowMillis())
        store.save(updated)
        PairingResult.Ok(updated)
    }

    private fun recordStray(sessionId: SessionId, linkId: UUID) = synchronized(lock) {
        store.load(sessionId)?.let { store.save(it.copy(strayLinkIds = it.strayLinkIds + linkId.toString())) }
    }

    /**
     * If the session gave up its route while a call was in flight, keep whatever that call may
     * have created on the cleanup list.
     */
    private fun withdrawnDuringCall(sessionId: SessionId, check: RouteCheck): Boolean = synchronized(lock) {
        val current = store.load(sessionId) ?: return false
        if (current.stage != PairingStage.Cancelled && !current.routeAbandoned) return false
        if (current.redeemAttempted || (check is RouteCheck.Verified && check.redeemed)) {
            store.save(current.copy(
                linkCleanupPending = true, route = Route.CleanupPending,
                strayLinkIds = if (check is RouteCheck.Mismatched) {
                    current.strayLinkIds + check.strayLinkId.toString()
                } else current.strayLinkIds,
            ))
        }
        true
    }

    /**
     * Retry outstanding cleanup: local trust release, then revocation of links this session
     * created. Links that predate it, or that anything else refers to, are preserved. Anything
     * that fails stays recorded for a later retry.
     */
    suspend fun retryCleanup(sessionId: SessionId): PairingResult = try {
        cleanUp(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        PairingResult.Rejected(toChatError(e))
    }

    private suspend fun cleanUp(sessionId: SessionId): PairingResult {
        synchronized(lock) {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
            finishTrustCleanup(session)
        }
        val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        if (linkOutOfReach(session)) return giveUpLinks(sessionId)
        for (id in session.strayLinkIds) {
            val routes = routes ?: return PairingResult.Rejected(cleanupPending())
            // The relay named this link; it may be someone else's, so ownership is checked first.
            val use = strayUse(session, id, routes) ?: continue
            if (use == LinkUse.Unused && !routes.revoke(UUID.fromString(id))) continue
            synchronized(lock) {
                store.load(sessionId)?.let {
                    val left = if (use == LinkUse.Claimed) setOf(id) else emptySet()
                    store.save(it.copy(strayLinkIds = it.strayLinkIds - id, retainedLinkIds = it.retainedLinkIds + left))
                }
            }
        }
        val retained = if (session.linkCleanupPending) revokeOwnedLinks(session) else null
        if (retained != null) {
            synchronized(lock) {
                store.load(sessionId)?.let {
                    store.save(it.copy(
                        linkCleanupPending = false, linkOwned = false, linkId = null, route = Route.Missing,
                        retainedLinkIds = it.retainedLinkIds + retained,
                    ))
                }
            }
        }
        val current = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        return if (current.needsCleanup()) PairingResult.Rejected(cleanupPending()) else PairingResult.Ok(current)
    }

    /** Whose a link is that a redemption returned although it does not bind this session's peer. */
    private enum class LinkUse {
        Unused,
        /** Another contact or pairing has it, or it predates this session: leave it alone. */
        InUse,
        /** Another pairing might own it: left in place and disclosed. */
        Claimed,
    }

    /** Null when the answer is not yet known, so cleanup stays pending. */
    private suspend fun strayUse(session: PairingSession, id: String, routes: PairingRouteCoordinator): LinkUse? {
        if (id in session.baselineLinkIds) return LinkUse.InUse
        val links = when (val listed = routes.links()) {
            is TransportResult.Ok -> listed.value
            is TransportResult.Failed -> return null
        }
        val link = links.firstOrNull { it.id.toString() == id }
        return synchronized(lock) {
            val scan = store.scan()
            when (linkReferencedElsewhere(session, id, discovered = false)) {
                null -> null
                true -> LinkUse.InUse
                false -> {
                    // Only a listed link that nothing else claims is known to be ours. A list that
                    // leaves it out, or a set-aside row, proves nothing, so it stays.
                    val claimed = link == null || scan.quarantined.isNotEmpty() ||
                        orphanClaimed(session, link, routes, scan) == true ||
                        scan.sessions.any { it.id != session.id && couldHaveOffered(it, link, routes) }
                    if (claimed) LinkUse.Claimed else LinkUse.Unused
                }
            }
        }
    }

    /** The relay cannot cancel a code: an offer stays redeemable until it expires. */
    private fun codeLive(session: PairingSession): Boolean = session.role == PairingRole.Initiator &&
        session.linkOfferCode != null &&
        session.linkOfferExpiresAt?.let { clock.nowMillis() / 1000 <= it + ROUTE_CLOCK_SKEW_SECONDS } == true

    /**
     * Whether another outstanding offer of ours could have created [link]. An offer is outstanding
     * while its code lives, and then until its cleanup has listed once more.
     */
    private fun couldHaveOffered(other: PairingSession, link: RouteLink, routes: PairingRouteCoordinator): Boolean =
        other.role == PairingRole.Initiator && other.linkOfferCode != null &&
            (codeLive(other) || other.isPending() || other.needsRoute() || other.linkCleanupPending) &&
            // The single-use code of an offer that created another link is spent.
            !(other.linkOwned && other.linkId != link.id.toString()) &&
            other.localEndpoint == routes.localEndpoint.toString() &&
            link.id.toString() !in other.baselineLinkIds &&
            (parseCanonicalUuid(other.offeredEndpoint)?.let { routes.binds(link, it) } != false)

    /**
     * Whether the endpoint or server this session used is no longer ours, so its links can never
     * be listed or revoked. A missing or unready client alone says nothing.
     */
    private fun linkOutOfReach(session: PairingSession): Boolean {
        if (session.localEndpoint == null) return false
        routes?.let { return session.localEndpoint != it.localEndpoint.toString() || session.origin != origin }
        val server = chatStore.transportDao().activeServer() ?: return true
        return server.origin != session.origin ||
            server.defaultEndpoint != null && server.defaultEndpoint != session.localEndpoint
    }

    /**
     * For a session whose links are out of reach. Once its code can no longer be redeemed the
     * cleanup ends, and what could not be revoked is disclosed. No relay call is made.
     */
    private fun giveUpLinks(sessionId: SessionId): PairingResult = synchronized(lock) {
        val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        if (!session.linkCleanupPending && session.strayLinkIds.isEmpty()) {
            return if (session.needsCleanup()) PairingResult.Rejected(cleanupPending())
            else PairingResult.Ok(session)
        }
        if (codeLive(session)) return PairingResult.Rejected(cleanupPending())
        val recorded = session.linkId.takeIf { session.linkOwned }
        val couldHaveCreated = if (session.role == PairingRole.Responder) session.redeemAttempted
            else session.linkOfferCode != null
        val updated = session.copy(
            linkCleanupPending = false, strayLinkIds = emptySet(), linkOwned = false, linkId = null,
            route = Route.Missing,
            retainedLinkIds = session.retainedLinkIds + session.strayLinkIds + listOfNotNull(recorded),
            linkMayRemain = session.linkMayRemain ||
                session.linkCleanupPending && recorded == null && couldHaveCreated,
        )
        store.save(updated)
        if (updated.needsCleanup()) PairingResult.Rejected(cleanupPending()) else PairingResult.Ok(updated)
    }

    /**
     * Whether a repair's link must be left for another repair of the same contact: this attempt
     * expired or was superseded, or a live one may still adopt it. Call with [lock] held.
     */
    private fun leftForRepair(session: PairingSession, scan: SessionScan): Boolean =
        session.mode == PairingMode.RouteOnly && (
            session.keepsOrphan || scan.sessions.any {
                it.id != session.id && it.mode == PairingMode.RouteOnly && it.contactId == session.contactId &&
                    !it.routeAbandoned && (it.isPending() && !it.isExpired(clock.nowMillis()) || it.needsRoute())
            }
            )

    /**
     * Null while cleanup must be repeated. Otherwise the links deliberately left in place because
     * a quarantined row or another outstanding offer may own them; this is usually empty.
     */
    private suspend fun revokeOwnedLinks(session: PairingSession): Set<String>? {
        val routes = routes ?: return null
        if (session.localEndpoint != routes.localEndpoint.toString()) return null
        val recorded = parseCanonicalUuid(session.linkId).takeIf { session.linkOwned }
        val offered = session.role == PairingRole.Initiator && session.linkOfferCode != null
        val couldHaveCreated = if (session.role == PairingRole.Responder) session.redeemAttempted else offered
        // Read before listing: a redemption after this listing is found by a later one.
        val redeemable = recorded == null && codeLive(session)
        val remote = parseCanonicalUuid(session.offeredEndpoint)
        val candidates: List<RouteLink> = if (recorded != null || !couldHaveCreated) {
            emptyList()
        } else {
            if (remote == null && !offered) return emptySet()
            val links = when (val listed = routes.links()) {
                is TransportResult.Ok -> listed.value
                is TransportResult.Failed -> return null
            }
            links.filter {
                it.id.toString() !in session.baselineLinkIds && if (remote != null) {
                    routes.binds(it, remote)
                } else {
                    it.from == routes.localEndpoint || it.to == routes.localEndpoint
                }
            }
        }
        var clean = true
        val retained = mutableSetOf<String>()
        if (recorded != null) {
            val referenced = synchronized(lock) {
                linkReferencedElsewhere(session, recorded.toString(), discovered = false)
            } ?: return null
            if (!referenced) {
                if (routes.revoke(recorded)) forgetRetained(recorded.toString()) else clean = false
            }
        }
        for (link in candidates) {
            val id = link.id.toString()
            var contested = false
            val referenced = synchronized(lock) {
                val scan = store.scan()
                if (remote != null) {
                    // Found only by endpoint pair, it may be the link of a row set aside since.
                    contested = scan.quarantined.any {
                        session.id.value.toString() in it.contemporarySessionIds
                    }
                    linkReferencedElsewhere(session, id, discovered = true)
                } else {
                    orphanClaimed(session, link, routes, scan)?.also {
                        contested = scan.quarantined.isNotEmpty() || scan.sessions.any { other ->
                            other.id != session.id && couldHaveOffered(other, link, routes)
                        }
                    }
                }
            } ?: return null
            if (referenced) continue
            if (synchronized(lock) { leftForRepair(session, store.scan()) }) contested = true
            if (contested) {
                retained += id
            } else if (routes.revoke(link.id)) {
                forgetRetained(id)
            } else {
                clean = false
            }
        }
        // An empty listing does not finish an offer whose code can still be redeemed.
        return retained.takeIf { clean && !redeemable }
    }

    /** A revoked link is no longer disclosed as left by any session. */
    private fun forgetRetained(linkId: String) = synchronized(lock) {
        for (session in store.scan().sessions) {
            if (linkId in session.retainedLinkIds) {
                store.save(session.copy(retainedLinkIds = session.retainedLinkIds - linkId))
            }
        }
    }

    /**
     * For an offer that names no peer yet: whether anything else claims [link]. Null when an
     * unreadable row might.
     */
    private fun orphanClaimed(
        session: PairingSession,
        link: RouteLink,
        routes: PairingRouteCoordinator,
        scan: SessionScan,
    ): Boolean? {
        val id = link.id.toString()
        if (hasRouteRow(id, activeOnly = false)) return true
        val claimed = scan.sessions.any { other ->
            other.id != session.id && !other.routeAbandoned && other.stage != PairingStage.Cancelled &&
                other.stage != PairingStage.Expired &&
                (other.linkId == id || other.expectedLinkId == id ||
                    (other.isPending() || other.needsRoute()) && other.role == PairingRole.Responder &&
                    parseCanonicalUuid(other.offeredEndpoint)?.let { routes.binds(link, it) } == true)
        }
        if (claimed) return true
        return if (scan.unreadable.isEmpty()) false else null
    }

    /** Null when the answer is not yet known, so cleanup stays pending. Called with [lock] held. */
    private fun linkReferencedElsewhere(session: PairingSession, linkId: String, discovered: Boolean): Boolean? {
        val scan = store.scan()
        val now = clock.nowMillis()
        val others = scan.sessions.filter { it.id != session.id }
        // Only a session that can still use a link protects it; ended ones must not strand it.
        val inUse = others.any {
            val holds = it.linkId == linkId && !it.routeAbandoned &&
                it.stage != PairingStage.Cancelled && it.stage != PairingStage.Expired
            // A link found only by endpoint pair may belong to another live exchange with that peer.
            val mayClaim = discovered && it.offeredEndpoint == session.offeredEndpoint &&
                ((it.isPending() && !it.isExpired(now)) || it.needsRoute())
            holds || mayClaim
        }
        if (inUse || hasRouteRow(linkId, activeOnly = true)) return true
        // An unanswered offer does not name its peer yet, so this link could turn out to be its link.
        val undecided = discovered && others.any {
            it.role == PairingRole.Initiator && it.isPending() && !it.isExpired(now) &&
                it.linkOfferCode != null && it.offeredEndpoint == null && linkId !in it.baselineLinkIds
        }
        return if (undecided || scan.unreadable.isNotEmpty()) null else false
    }

    /**
     * Atomically record the verified route. A session is only marked active on the account the
     * call began with and with its route row saved. A verified link that can no longer be used is
     * saved for revocation.
     */
    private fun promote(
        sessionId: SessionId,
        started: PairingSession,
        account: ServerEntity,
        snapshot: RouteSnapshot,
        check: RouteCheck.Verified,
        remote: UUID,
        response: String?,
    ): PairingResult = synchronized(lock) {
        val routes = requireNotNull(routes)
        fun unusable(): PairingResult {
            // A repair on the same account leaves its link for the next one.
            if (started.mode != PairingMode.RouteOnly || !sameAccount(account, routes)) {
                condemn(sessionId, snapshot.contactId, account, routes, remote, check)
            }
            return PairingResult.Rejected(staleRoute())
        }
        // Engine reads stay outside the app transaction.
        if (!relationshipActive(started)) return unusable()
        var condemned = false
        val result = chatStore.inTransaction {
            val current = store.load(sessionId) ?: return@inTransaction PairingResult.Rejected(notFound())
            val unchanged = current.needsRoute() && current.relationshipId == started.relationshipId &&
                current.offeredEndpoint == started.offeredEndpoint && routeSnapshot(current) == snapshot &&
                contactPermitsRoute(current) && repairCurrent(current, snapshot)
            val held = sameAccount(account, routes)
            if (!unchanged || !held) {
                // A change that only makes this attempt stale leaves the link for the next one.
                condemned = !held || current.mode != PairingMode.RouteOnly &&
                    (current.stage == PairingStage.Cancelled || current.routeAbandoned || !contactPermitsRoute(current))
                return@inTransaction PairingResult.Rejected(staleRoute())
            }
            val repair = current.mode == PairingMode.RouteOnly
            if (snapshot.contactId == null) return@inTransaction PairingResult.Rejected(routeUnavailable())
            val owned = if (current.role == PairingRole.Responder) {
                check.redeemed || current.redeemAttempted
            } else {
                // Without an offer there is no baseline and nothing of ours to claim.
                current.linkOfferCode != null && check.link.id.toString() !in current.baselineLinkIds
            }
            if (!linkUsable(snapshot.contactId, check.link.id, routes.localEndpoint, remote)) {
                return@inTransaction PairingResult.Rejected(mismatch())
            }
            val updated = current.copy(
                route = Route.Active, linkId = check.link.id.toString(), linkOwned = owned,
                localEndpoint = routes.localEndpoint.toString(), createdAtMs = clock.nowMillis(),
                sealedEnvelope = response ?: current.sealedEnvelope,
                // The offerer got here through the peer's authenticated response.
                remoteCompletionKnown = current.remoteCompletionKnown ||
                    repair && current.role == PairingRole.Initiator,
            )
            publishRoute(snapshot.contactId, check.link.id, routes.localEndpoint, remote)
            // Thrown, so that nothing of this promotion is kept.
            val row = chatStore.transportDao().activeRoute(snapshot.contactId)
            if (row == null || row.linkId != check.link.id.toString() || row.serverId != account.id) {
                throw RouteRefusal(routeUnavailable())
            }
            if (repair && current.role == PairingRole.Initiator) closeRepairWindows(current.contactId)
            store.save(updated)
            PairingResult.Ok(updated)
        }
        if (condemned) condemn(sessionId, snapshot.contactId, account, routes, remote, check)
        result
    }

    /**
     * Saves a cleanup record for a verified link that this session made and that must not be used,
     * and gives up the session's route. A link that is someone else's is left alone.
     */
    private fun condemn(
        sessionId: SessionId,
        contactId: String?,
        account: ServerEntity,
        routes: PairingRouteCoordinator,
        remote: UUID,
        check: RouteCheck.Verified,
    ) = synchronized(lock) {
        chatStore.inTransaction {
            val session = store.load(sessionId) ?: return@inTransaction
            val id = check.link.id.toString()
            val owned = if (session.role == PairingRole.Responder) check.redeemed || session.redeemAttempted
                else session.linkOfferCode != null && id !in session.baselineLinkIds
            if (!owned || hasRouteRow(id, activeOnly = false)) return@inTransaction
            // Another unfinished pairing on the same account may own it. Nothing on a replaced
            // account can use it any more.
            val used = if (sameAccount(account, routes)) linkReferencedElsewhere(session, id, discovered = true)
                else false
            if (used == true) return@inTransaction
            val abandoned = session.copy(routeAbandoned = true, createdAtMs = clock.nowMillis())
            if (used == null || contactId == null) {
                // Not yet known: the session keeps the link and its own cleanup decides.
                store.save(abandoned.copy(
                    linkId = id, linkOwned = true, linkCleanupPending = true, route = Route.CleanupPending,
                ))
                return@inTransaction
            }
            jobs.condemnLink(
                contactId, account.id, id, routes.localEndpoint.toString(), remote.toString(), clock.nowMillis(),
            )
            store.save(abandoned.copy(
                linkId = null, linkOwned = false, linkCleanupPending = false, linkMayRemain = false,
                strayLinkIds = session.strayLinkIds - id, retainedLinkIds = session.retainedLinkIds - id,
                route = Route.Missing,
            ))
        }
    }

    /** A link ID is recorded once: it is new, or it is already this contact's exact active route. */
    private fun linkUsable(contactId: String?, linkId: UUID, local: UUID, remote: UUID): Boolean {
        if (!hasRouteRow(linkId.toString(), activeOnly = false)) return true
        val active = contactId?.let { chatStore.transportDao().activeRoute(it) } ?: return false
        return active.linkId == linkId.toString() && active.localEndpoint == local.toString() &&
            active.remoteEndpoint == remote.toString()
    }

    private fun publishRoute(contactId: String?, linkId: UUID, local: UUID, remote: UUID) {
        if (contactId == null) return
        val transport = chatStore.transportDao()
        val server = transport.activeServer()?.takeIf { it.origin == origin } ?: return
        val previous = transport.activeRoute(contactId)
        if (previous != null && previous.linkId == linkId.toString() && previous.serverId == server.id &&
            previous.localEndpoint == local.toString() && previous.remoteEndpoint == remote.toString()
        ) return
        val now = clock.nowMillis()
        if (previous != null) {
            // Only the link being replaced is revoked, by a durable job committed with the new route.
            if (previous.linkId == linkId.toString()) transport.retireRoute(previous.id, now, now)
            else RoomLifecycleStore(chatStore).replaceRoute(previous.id, now)
        }
        transport.insertRoute(RouteEntity(
            id = chatStore.newId(), linkId = linkId.toString(), contactId = contactId, serverId = server.id,
            localEndpoint = local.toString(), remoteEndpoint = remote.toString(), status = RouteState.Active,
            generation = lastGeneration(contactId)?.let { it + 1 } ?: 0L, activeKey = contactId,
            createdAtMs = now, updatedAtMs = now, retiredAtMs = null,
        ))
    }

    // ------------------------------------------------------------------------
    // Route-only repair: an exact offer and response for existing pinned trust.
    // It creates, rotates and revokes no trust and releases no queued message.
    // ------------------------------------------------------------------------

    /** The contact's existing relationship, or the reason it cannot be repaired. */
    private fun repairTarget(contact: ContactEntity?): Pair<RelationshipId?, ChatError?> {
        if (contact == null || contact.retiredAtMs != null) return null to mismatch()
        if (contact.blocked) return null to wrong(ErrorCode.Blocked, "contact is blocked")
        val replacementNeeded = wrong(ErrorCode.ReplacementRequired, "contact has no verified relationship")
        if (contact.trust != StorageTrust.Verified) return null to replacementNeeded
        val relationship = e2ee.relationships().firstOrNull {
            it.state == RelationshipState.ACTIVE && it.relationshipId.toHex() == contact.relationshipId &&
                it.peerIdentityId.toHex() == contact.activeIdentityId
        } ?: return null to replacementNeeded
        return relationship.relationshipId to null
    }

    /** Route-only work is bound to the contact and route generation it was created against. */
    private fun repairCurrent(session: PairingSession, now: RouteSnapshot): Boolean =
        session.mode != PairingMode.RouteOnly || (
            now.contactId == session.contactId && now.routeId == session.contactRouteId &&
                now.contactUpdatedAtMs == session.contactUpdatedAtMs &&
                (now.routeGeneration ?: NO_ROUTE_GENERATION) == session.routeGeneration
            )

    private fun repairSession(
        role: PairingRole,
        stage: PairingStage,
        exchangeId: UUID,
        contact: ContactEntity,
        relationshipId: RelationshipId,
    ): PairingSession {
        val now = clock.nowMillis()
        val peer = requireNotNull(contact.activeIdentityId)
        return PairingSession(
            id = SessionId(UUID.randomUUID()), mode = PairingMode.RouteOnly, role = role, stage = stage,
            expiresAt = Instant.ofEpochMilli(now + invitationLifetimeMillis), fingerprint = peer, source = null,
            review = ReviewHandle(UUID.randomUUID()), route = Route.Missing, remoteCompletionKnown = false,
            displayHint = null, error = null, exchangeId = exchangeId, invitationId = null,
            invitationText = null, responseText = null, localIdentityId = localIdentityId,
            expectedPeerIdentityId = peer, origin = origin,
            routeGeneration = lastGeneration(contact.id) ?: NO_ROUTE_GENERATION,
            contactRouteId = chatStore.transportDao().activeRoute(contact.id)?.id,
            contactUpdatedAtMs = contact.updatedAtMs, linkId = null, linkOfferCode = null,
            linkOfferExpiresAt = null, relationshipId = relationshipId, replacing = false, createdAtMs = now,
            relationshipOwnership = RelationshipOwnership.Borrowed, contactId = contact.id,
            accountRef = accountRef(),
        )
    }

    private fun startRouteRepair(contactId: String?): PairingResult = synchronized(lock) {
        if (!routeOnlyEnabled) return PairingResult.Rejected(unsupportedRouteOnly())
        try {
            val contact = contactId?.let { chatStore.installationDao().contact(it) }
                ?: return PairingResult.Rejected(notFound())
            val (relationshipId, problem) = repairTarget(contact)
            if (relationshipId == null) return PairingResult.Rejected(requireNotNull(problem))
            if (contact.activeIdentityId == localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self route is not allowed"))
            }
            abandonRepairs(contact.id)
            val session = repairSession(
                PairingRole.Initiator, PairingStage.Invitation, UUID.randomUUID(), contact, relationshipId,
            )
            store.save(session)
            PairingResult.Ok(session)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /**
     * Gives up every older route attempt for this contact, keeping trust. True when none of them
     * can still promote. Their links are released by [retryCleanup].
     */
    fun abandonRepairs(contactId: String): Boolean = synchronized(lock) {
        val peer = chatStore.installationDao().contact(contactId)?.activeIdentityId
        var done = abandonRepairSessions { it.contactId == contactId }
        for (session in store.scan().sessions) {
            if (session.mode != PairingMode.RouteOnly && session.needsRoute() &&
                session.expectedPeerIdentityId == peer
            ) {
                if (keepIdentityOnly(session.id) !is PairingResult.Ok) done = false
            }
        }
        done
    }

    /** Supersedes the live route-only sessions that [matches], except [except]. */
    private fun abandonRepairSessions(
        except: SessionId? = null,
        matches: (PairingSession) -> Boolean,
    ): Boolean = synchronized(lock) {
        var done = true
        for (session in store.scan().sessions) {
            if (session.id == except || session.mode != PairingMode.RouteOnly || !matches(session)) continue
            if (!session.isPending() && !session.needsRoute()) continue
            if (withdraw(session.id, completedAllowed = true, keepsOrphan = true) !is PairingResult.Ok) done = false
        }
        done
    }

    /**
     * For a disconnect, block, removal or server switch: cancels the route-only sessions that
     * [matches] and has every link they or earlier ones left for adoption revoked after all.
     */
    internal fun disableRepairs(matches: (PairingSession) -> Boolean): Boolean = synchronized(lock) {
        var done = true
        for (session in store.scan().sessions) {
            if (session.mode != PairingMode.RouteOnly || !matches(session)) continue
            if (session.isPending() || session.needsRoute()) {
                if (withdraw(session.id, completedAllowed = true) !is PairingResult.Ok) done = false
            } else if (session.keepsOrphan || session.retainedLinkIds.isNotEmpty()) {
                val left = session.retainedLinkIds.isNotEmpty()
                store.save(session.copy(
                    keepsOrphan = false, retainedLinkIds = emptySet(),
                    linkCleanupPending = session.linkCleanupPending || left,
                    route = if (left) Route.CleanupPending else session.route,
                ))
            }
        }
        done
    }

    /** Called with [lock] held, after the relay issued the code of [offered]. */
    private fun recordRepairOffer(offered: PairingSession, routes: PairingRouteCoordinator): PairingResult {
        val contact = offered.contactId?.let { chatStore.installationDao().contact(it) }
        val (relationshipId, problem) = repairTarget(contact)
        if (relationshipId == null) return PairingResult.Rejected(requireNotNull(problem))
        if (relationshipId != offered.relationshipId || !repairCurrent(offered, routeSnapshot(offered))) {
            return PairingResult.Rejected(staleRoute())
        }
        val now = clock.nowMillis()
        val expires = minOf(
            requireNotNull(offered.expiresAt).toEpochMilli() / 1000, requireNotNull(offered.linkOfferExpiresAt),
        )
        if (expires <= now / 1000) return PairingResult.Rejected(expired())
        val payload = RoutePayload.Offer(
            offered.exchangeId, origin, now / 1000, expires, routes.localEndpoint,
            requireNotNull(offered.linkOfferCode),
        ).encode()
        val updated = offered.copy(
            expiresAt = Instant.ofEpochSecond(expires),
            sealedEnvelope = encodeEnvelope(e2ee.seal(relationshipId, payload).envelopeBytes()),
            offerDigest = RoutePayload.digest(payload), offerExpiresAtEpochSeconds = expires,
        )
        chatStore.inTransaction {
            store.save(updated)
            openRepairWindow(requireNotNull(updated.contactId), updated.id, routes.localEndpoint)
        }
        return PairingResult.Ok(updated)
    }

    /** Call inside a transaction. */
    private fun openRepairWindow(contactId: String, sessionId: SessionId, endpoint: UUID) {
        val now = clock.nowMillis()
        val job = CleanupJob(CleanupKind.RepairWindow, contactId, "${sessionId.value}|$endpoint")
        jobs.schedule(job, now)
        jobs.updateJob(job.copy(nextAttemptAtMs = now + REPAIR_WINDOW_MS), now)
    }

    /** Call inside a transaction. */
    private fun closeRepairWindows(contactId: String?) {
        for (job in jobs.jobs()) {
            if (job.kind == CleanupKind.RepairWindow && job.contactId == contactId) {
                jobs.completeJob(job, clock.nowMillis())
            }
        }
    }

    /**
     * Opens the sealed envelope of a route artifact without accepting it, so no replay state is
     * written and an envelope that cannot be read yet is not taken into custody.
     */
    private fun openRoute(sealed: String?): OpenedRoute {
        val envelope = sealed?.let(::decodeEnvelope) ?: throw RouteRefusal(mismatch())
        val opened = e2ee.open(envelope)
        return when (opened.status) {
            OpenResult.Status.VERIFIED -> {
                val message = requireNotNull(opened.verifiedMessage)
                val bytes = message.payload()
                val payload = RoutePayload.decode(bytes) ?: throw RouteRefusal(mismatch())
                OpenedRoute(message, bytes, payload)
            }
            OpenResult.Status.PAIRING_DEFERRED -> throw RouteRefusal(
                wrong(ErrorCode.VerificationRequired, "finish pairing first"),
            )
            OpenResult.Status.TRANSIENT -> throw RouteRefusal(
                wrong(ErrorCode.Temporary, "cannot open yet", true, NextAction.Retry),
            )
            OpenResult.Status.IDENTITY_UNAVAILABLE -> throw RouteRefusal(
                wrong(ErrorCode.KeyUnavailable, "identity unavailable"),
            )
            OpenResult.Status.PERMANENT_REJECT -> throw RouteRefusal(
                if (opened.category == ErrorCategory.PEER_REVOKED) {
                    wrong(ErrorCode.ReplacementRequired, "relationship revoked")
                } else mismatch(),
            )
        }
    }

    /** Called with [lock] held. Everything read here is authenticated as the pinned peer's. */
    private fun importRouteOnly(artifact: PairingArtifact, text: String, source: PairingSource): PairingResult {
        val routes = routes ?: return PairingResult.Rejected(routeUnavailable())
        val now = clock.nowMillis()
        existingImport(text, now)?.let { return it }
        val opened = openRoute(artifact.sealedEnvelope)
        val payload = opened.payload
        val sender = opened.message.senderIdentityId.toHex()
        if (sender == localIdentityId || payload.exchangeId != artifact.exchangeId) {
            return PairingResult.Rejected(mismatch())
        }
        if (payload.origin != origin) {
            return PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "offer origin does not match configured origin"))
        }
        if (!payload.current(now / 1000)) return PairingResult.Rejected(expired())
        if (isBlockedPeer(sender)) return PairingResult.Rejected(wrong(ErrorCode.Blocked, "peer is blocked"))
        val session: PairingSession
        val remote: UUID
        when (artifact) {
            is PairingArtifact.Invitation -> {
                if (payload !is RoutePayload.Offer) return PairingResult.Rejected(mismatch())
                remote = payload.offerEndpoint
                val contact = chatStore.installationDao().contactByActiveIdentity(sender)
                    ?: return PairingResult.Rejected(mismatch())
                val (relationshipId, problem) = repairTarget(contact)
                if (relationshipId == null) return PairingResult.Rejected(requireNotNull(problem))
                if (relationshipId != opened.message.relationshipId) return PairingResult.Rejected(mismatch())
                session = repairSession(
                    PairingRole.Responder, PairingStage.Review, artifact.exchangeId, contact, relationshipId,
                ).copy(
                    expiresAt = Instant.ofEpochMilli(
                        minOf(
                            now + invitationLifetimeMillis,
                            (payload.expiresAt + ROUTE_CLOCK_SKEW_SECONDS + 1) * 1000,
                        ),
                    ),
                    localEndpoint = routes.localEndpoint.toString(), linkOfferCode = payload.linkCode,
                    offerDigest = RoutePayload.digest(opened.bytes),
                    offerExpiresAtEpochSeconds = payload.expiresAt,
                )
            }
            is PairingArtifact.Response -> {
                if (payload !is RoutePayload.Response || artifact.reference != artifact.exchangeId) {
                    return PairingResult.Rejected(mismatch())
                }
                remote = payload.answerEndpoint
                // Only the outstanding offer to this exact peer can be answered.
                val scan = store.scan()
                val pending = scan.sessions.singleOrNull {
                    it.isPending() && it.mode == PairingMode.RouteOnly && it.role == PairingRole.Initiator &&
                        it.exchangeId == artifact.exchangeId && it.expectedPeerIdentityId == sender &&
                        it.linkOfferCode != null && it.localIdentityId == localIdentityId
                } ?: return PairingResult.Rejected(
                    scan.unreadable.firstOrNull()?.let { toChatError(it) } ?: mismatch(),
                )
                // A recorded approval must be finished with the artifact it was made for.
                if (pending.approvalMessageId != null) return PairingResult.Rejected(mismatch())
                if (pending.isExpired(now)) return PairingResult.Rejected(expired())
                if (opened.message.relationshipId != pending.relationshipId ||
                    payload.offerDigest != pending.offerDigest ||
                    payload.offerEndpoint.toString() != pending.localEndpoint ||
                    payload.offerEndpoint != routes.localEndpoint ||
                    payload.expiresAt > requireNotNull(pending.offerExpiresAtEpochSeconds)
                ) return PairingResult.Rejected(mismatch())
                session = pending.copy(
                    stage = PairingStage.Response, review = ReviewHandle(UUID.randomUUID()),
                    expectedLinkId = payload.linkId.toString(),
                )
            }
        }
        if (remote == routes.localEndpoint) {
            return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self route is not allowed"))
        }
        val imported = session.copy(
            source = source, wrapperText = text, offeredEndpoint = remote.toString(),
            offeredFingerprint = sender, createdAtMs = now,
        )
        store.save(imported)
        return PairingResult.Ok(imported)
    }

    /** Opens the retained artifact again and re-checks every value bound at import. */
    private fun rebindRoute(session: PairingSession): OpenedRoute {
        val wrapper = session.wrapperText ?: throw RouteRefusal(mismatch())
        val artifact = try {
            PairingArtifactCodec().decode(wrapper)
        } catch (e: PairingArtifactException) {
            throw RouteRefusal(mismatch())
        }
        val responder = session.role == PairingRole.Responder
        val opened = openRoute(artifact.sealedEnvelope)
        val payload = opened.payload
        if (payload.origin != origin || session.origin != origin) {
            throw RouteRefusal(wrong(ErrorCode.WrongOrigin, "origin binding changed"))
        }
        val bound = artifact.mode == PairingMode.RouteOnly && artifact.exchangeId == session.exchangeId &&
            payload.exchangeId == session.exchangeId &&
            opened.message.senderIdentityId.toHex() == session.expectedPeerIdentityId &&
            opened.message.relationshipId == session.relationshipId &&
            session.offeredFingerprint == session.expectedPeerIdentityId &&
            if (responder) {
                artifact is PairingArtifact.Invitation && payload is RoutePayload.Offer &&
                    payload.offerEndpoint.toString() == session.offeredEndpoint &&
                    payload.linkCode == session.linkOfferCode &&
                    payload.expiresAt == session.offerExpiresAtEpochSeconds &&
                    RoutePayload.digest(opened.bytes) == session.offerDigest
            } else {
                artifact is PairingArtifact.Response && payload is RoutePayload.Response &&
                    payload.offerDigest == session.offerDigest &&
                    payload.offerEndpoint.toString() == session.localEndpoint &&
                    payload.answerEndpoint.toString() == session.offeredEndpoint &&
                    payload.linkId.toString() == session.expectedLinkId
            }
        if (!bound) throw RouteRefusal(mismatch())
        return opened
    }

    /**
     * Records the user's approval of this exact artifact, then accepts
     * the envelope once. The link is established afterwards by [retryPairingRoute]. Called with
     * [lock] held.
     */
    private fun approveRouteOnly(session: PairingSession, replace: ContactId?): PairingResult {
        if (!routeOnlyEnabled) return PairingResult.Rejected(unsupportedRouteOnly())
        val expectedStage =
            if (session.role == PairingRole.Responder) PairingStage.Review else PairingStage.Response
        if (session.stage != expectedStage || replace != null) return PairingResult.Rejected(mismatch())
        val opened = rebindRoute(session)
        val messageId = opened.message.messageId.toHex()
        val digest = opened.message.contentDigest.toHex()
        val committed = session.approvalMessageId != null
        if (committed) {
            if (session.approvalMessageId != messageId || session.approvalDigest != digest) {
                return PairingResult.Rejected(mismatch())
            }
        } else if (!opened.payload.current(clock.nowMillis() / 1000)) {
            return PairingResult.Rejected(expired())
        }
        val (relationshipId, problem) =
            repairTarget(session.contactId?.let { chatStore.installationDao().contact(it) })
        if (relationshipId == null) return PairingResult.Rejected(requireNotNull(problem))
        if (relationshipId != session.relationshipId || !repairCurrent(session, routeSnapshot(session))) {
            return PairingResult.Rejected(staleRoute())
        }
        val routes = routes ?: return PairingResult.Rejected(routeUnavailable())
        // Record the decision first. If this fails the envelope is not accepted.
        val recording = session.copy(
            approvalMessageId = messageId, approvalDigest = digest, createdAtMs = clock.nowMillis(),
        )
        store.save(recording)
        val refusal = when (e2ee.acceptVerified(opened.message) { _, _ -> }.outcome) {
            ReceiveOutcome.ACCEPTED -> null
            // Only the session that recorded the intent may finish an earlier acceptance.
            ReceiveOutcome.DUPLICATE -> if (committed) null else mismatch()
            ReceiveOutcome.PERMANENT_REJECT -> mismatch()
            ReceiveOutcome.IDENTITY_UNAVAILABLE -> wrong(ErrorCode.KeyUnavailable, "identity unavailable")
            ReceiveOutcome.TRANSIENT, ReceiveOutcome.PAIRING_DEFERRED ->
                // The outcome is unknown, so the intent stays for a repeat.
                return PairingResult.Rejected(
                    wrong(ErrorCode.Temporary, "acceptance failed", true, NextAction.Retry),
                )
        }
        if (refusal != null) {
            if (!committed) store.save(session)
            return PairingResult.Rejected(refusal)
        }
        val updated = recording.copy(
            stage = PairingStage.Paired, route = Route.Pending,
            localEndpoint = session.localEndpoint ?: routes.localEndpoint.toString(),
        )
        store.save(updated)
        if (updated.role == PairingRole.Responder) {
            val contactId = requireNotNull(updated.contactId)
            abandonRepairSessions(except = updated.id) { it.contactId == contactId }
        }
        return PairingResult.Ok(updated)
    }

    /** The responder's sealed answer. It can only be written once the link is known. */
    private fun sealResponse(session: PairingSession, local: UUID, remote: UUID, linkId: UUID): String {
        val offerExpires = requireNotNull(session.offerExpiresAtEpochSeconds)
        // Within the offer's lifetime even when approval finished late or the clocks differ.
        val issued = (clock.nowMillis() / 1000)
            .coerceIn(offerExpires - ROUTE_MAX_LIFETIME_SECONDS, offerExpires - 1)
        val payload = RoutePayload.Response(
            session.exchangeId, origin, issued, offerExpires, remote,
            requireNotNull(session.offerDigest), local, linkId,
        ).encode()
        return encodeEnvelope(e2ee.seal(requireNotNull(session.relationshipId), payload).envelopeBytes())
    }

    /**
     * A retired link of this contact that the relay still lists blocks a new link on its endpoint
     * pair and must not be adopted again, so it is revoked before the offer is requested or
     * redeemed. This includes a replaced link whose revocation job has not run yet. [remote] is null while the offerer does not know the peer's endpoint.
     */
    private suspend fun clearCondemned(
        contactId: String?,
        routes: PairingRouteCoordinator,
        remote: UUID?,
    ): ChatError? {
        if (contactId == null) return mismatch()
        val transport = chatStore.transportDao()
        val ids = chatStore.supportDatabase().query(
            "SELECT id FROM route WHERE contactId = ? AND localEndpoint = ? AND activeKey IS NULL",
            arrayOf<Any>(contactId, routes.localEndpoint.toString()),
        ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
        val rows = ids.mapNotNull(transport::route)
            .filter { remote == null || it.remoteEndpoint == remote.toString() }
        if (rows.isEmpty()) return null
        val live = when (val listed = routes.links()) {
            is TransportResult.Ok -> listed.value.map { it.id.toString() }.toSet()
            is TransportResult.Failed -> return transportError(listed.kind)
        }
        for (row in rows) {
            if (row.linkId !in live || transport.hasActiveRouteRow(row.linkId)) continue
            val linkId = parseCanonicalUuid(row.linkId) ?: return cleanupPending()
            if (!routes.revoke(linkId)) return cleanupPending()
            transport.updateRoute(row.copy(status = RouteState.Revoked, updatedAtMs = clock.nowMillis()))
        }
        return null
    }

    // ========================================================================
    // Peer confirmation
    // ========================================================================

    /** Relationships with no session waiting to hear from its peer, so traffic need not scan. */
    private val nothingAwaited = HashSet<String>()

    /**
     * An authenticated message of this relationship was accepted: both sides approved and the link
     * carries traffic. Call outside any app transaction. Repeating it changes nothing. True when
     * this is what a session was waiting for.
     */
    fun confirmPeer(relationshipId: String): Boolean = synchronized(lock) {
        if (relationshipId in nothingAwaited) return false
        val scan = store.scan()
        val waiting = scan.sessions.filter {
            it.peerConfirmation == PeerConfirmation.Awaited && it.relationshipId?.toHex() == relationshipId
        }
        waiting.forEach {
            store.save(it.copy(peerConfirmation = PeerConfirmation.Confirmed, remoteCompletionKnown = true))
        }
        if (scan.unreadable.isEmpty()) nothingAwaited += relationshipId
        waiting.isNotEmpty()
    }

    /**
     * Relationships whose inviter has not been heard from, so it may never have received or approved
     * our response. What is sent to it now could only be lost with its invitation.
     */
    fun unansweredResponses(): Set<String> = synchronized(lock) {
        store.scan().sessions.filter {
            it.role == PairingRole.Responder && it.peerConfirmation == PeerConfirmation.Awaited
        }.mapNotNullTo(HashSet()) { it.relationshipId?.toHex() }
    }

    /** The user has been told that this pairing succeeded. */
    fun markAnnounced(sessionId: SessionId): PairingResult = synchronized(lock) {
        try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
            if (session.peerConfirmation != PeerConfirmation.Confirmed) return PairingResult.Ok(session)
            val updated = session.copy(peerConfirmation = PeerConfirmation.Announced)
            store.save(updated)
            PairingResult.Ok(updated)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    // ========================================================================
    // Contact publication and unpublished trust
    // ========================================================================

    /**
     * Publish the contact and conversation of an approved pairing. Idempotent and safe after any
     * process death. Call after approval, and again before expecting inbound messages.
     *
     * If the session's route was verified before an active server was recorded, no route row was
     * written; once one exists the session returns to [Route.Pending] so that
     * [retryPairingRoute] verifies the link again and records it.
     */
    fun publishContact(sessionId: SessionId): PublicationResult = synchronized(lock) {
        try {
            val session = store.load(sessionId) ?: return PublicationResult.Rejected(notFound())
            if (session.mode == PairingMode.RouteOnly || session.stage != PairingStage.Paired) {
                return PublicationResult.Rejected(wrong(ErrorCode.Invalid, "session has no identity to publish"))
            }
            if (session.localIdentityId != localIdentityId) {
                return PublicationResult.Rejected(wrong(ErrorCode.SetupRequired, "local identity changed"))
            }
            val peer = session.expectedPeerIdentityId
            val relationshipId = session.relationshipId
            if (peer == null || relationshipId == null || !relationshipActive(session)) {
                return PublicationResult.Rejected(
                    wrong(ErrorCode.ReplacementRequired, "approved relationship is no longer active"),
                )
            }
            val publication = publisher.publish(
                ApprovedIdentity(
                    peerIdentityId = peer, relationshipId = relationshipId.toHex(),
                    replaceContactId = session.approval?.replaceContactId,
                    replaceRelationshipId = session.approval?.replaceRelationshipId,
                    offeredEndpoint = session.offeredEndpoint,
                ),
            )
            when (publication) {
                is Publication.Refused -> PublicationResult.Rejected(publication.error)
                is Publication.Published -> PublicationResult.Published(
                    reverifyUnrecordedRoute(session, publication.contactId),
                    publication.contactId, publication.conversationId, publication.changed,
                )
            }
        } catch (e: Exception) {
            PublicationResult.Rejected(toChatError(e))
        }
    }

    private fun reverifyUnrecordedRoute(session: PairingSession, contactId: String): PairingSession {
        val linkId = session.linkId
        if (session.route != Route.Active || linkId == null) return session
        val transport = chatStore.transportDao()
        if (session.origin != origin || transport.activeServer()?.origin != origin) return session
        if (!contactPermitsRoute(session)) return session
        // Any earlier row, even a retired one, means the route has since been managed elsewhere.
        if (lastGeneration(contactId) != null || hasRouteRow(linkId, activeOnly = false)) return session
        val pending = session.copy(route = Route.Pending, createdAtMs = clock.nowMillis())
        store.save(pending)
        return pending
    }

    /**
     * Startup recovery: publish every approved identity whose relationship is still ACTIVE.
     * Approvals the engine committed but the session never recorded are not finished here; they
     * stay in [recoverPending] for the user to approve again.
     */
    fun publishRecovered(): PublicationRecovery = synchronized(lock) {
        finishCommittedApprovals()
        val scan = store.scan()
        val published = mutableListOf<PublicationResult.Published>()
        val failed = mutableMapOf<SessionId, ChatError>()
        val active = try {
            e2ee.relationships().filter { it.state == RelationshipState.ACTIVE }.map { it.relationshipId }.toSet()
        } catch (e: Exception) {
            null
        }
        val candidates = scan.sessions
            .filter { it.stage == PairingStage.Paired && it.mode != PairingMode.RouteOnly }
            // A recorded continuity choice must be applied before a plain session for the same trust.
            .sortedWith(compareBy({ it.approval?.replaceContactId == null }, { it.createdAtMs }))
        for (session in candidates) {
            // Superseded or revoked trust has nothing left to publish.
            if (active != null && session.relationshipId !in active) continue
            when (val result = publishContact(session.id)) {
                is PublicationResult.Published -> published.add(result)
                is PublicationResult.Rejected -> failed[session.id] = result.error
            }
        }
        PublicationRecovery(published, failed, scan.unreadable, scan.quarantined)
    }

    /**
     * Completes the record of an approval the process did not live to finish: the engine already
     * holds the trust, so this repeats the user's own recorded decision and nothing else, whether or
     * not the invitation has expired since. One that cannot be completed stays listed by
     * [unpublishedTrust] for the user.
     */
    private fun finishCommittedApprovals() {
        for (session in store.scan().sessions) {
            val recorded = session.approval ?: continue
            val review = session.review ?: continue
            if (!session.isPending() || session.mode == PairingMode.RouteOnly) continue
            try {
                if (committedRelationship(session) == null) continue
                val replace = recorded.replaceContactId?.let { ContactId(UUID.fromString(it)) }
                approve(session.id, review, replace, null)
            } catch (_: Exception) {
                // A temporary key or storage failure: tried again by the next recovery.
            }
        }
    }

    /**
     * ACTIVE relationships that no contact refers to, which would otherwise make a new pairing with
     * the same peer fail with [ErrorCode.ReplacementRequired]. The user resolves each one by
     * finishing publication, [approveReplacingUnpublished] or [revokeUnpublishedTrust].
     * Throws nothing about the trust itself; engine or storage failures are returned as rejections.
     */
    fun unpublishedTrust(): Admission<List<UnpublishedTrust>> = synchronized(lock) {
        try {
            val sessions = store.scan().sessions.filter { it.mode != PairingMode.RouteOnly }
            val listed = e2ee.relationships()
                .filter { it.state == RelationshipState.ACTIVE && !publisher.isReferenced(it.relationshipId.toHex()) }
                .map { relationship ->
                    UnpublishedTrust(
                        relationshipId = relationship.relationshipId.toHex(),
                        peerFingerprint = relationship.peerIdentityId.toHex(),
                        resumable = sessionsFor(sessions, relationship.relationshipId)
                            // One made at another server can never be completed at this one.
                            .filter {
                                (it.isPending() || it.stage == PairingStage.Paired) &&
                                    (it.origin == null || it.origin == origin)
                            }
                            .map { it.id },
                    )
                }
            Admission.Accepted(listed)
        } catch (e: Exception) {
            Admission.Rejected(toChatError(e))
        }
    }

    /**
     * The user's explicit decision to end trust that no contact refers to. [confirmedFingerprint]
     * must be the peer the user was shown. Sessions tied to the relationship are cancelled first,
     * so an interrupted revocation leaves the trust listed and nothing able to publish it.
     */
    fun revokeUnpublishedTrust(relationshipId: String, confirmedFingerprint: String): Admission<Unit> =
        synchronized(lock) {
            try {
                val relationship = e2ee.relationships().firstOrNull { it.relationshipId.toHex() == relationshipId }
                    ?: return Admission.Rejected(notFound())
                if (normalizeFingerprint(confirmedFingerprint) != relationship.peerIdentityId.toHex()) {
                    return Admission.Rejected(wrong(ErrorCode.VerificationRequired, "fingerprint did not match"))
                }
                if (relationship.state != RelationshipState.ACTIVE) return Admission.Accepted(Unit)
                if (publisher.isReferenced(relationshipId)) {
                    return Admission.Rejected(wrong(ErrorCode.Invalid, "trust belongs to a contact"))
                }
                transientlyUnreadable()?.let { return Admission.Rejected(toChatError(it)) }
                val sessions = store.scan().sessions.filter { it.mode != PairingMode.RouteOnly }
                for (session in sessionsFor(sessions, relationship.relationshipId)) {
                    if (session.stage == PairingStage.Cancelled) continue
                    val links = mayHaveLink(session)
                    store.save(session.copy(
                        stage = PairingStage.Cancelled, error = declined(), createdAtMs = clock.nowMillis(),
                        relationshipId = relationship.relationshipId,
                        relationshipOwnership = RelationshipOwnership.Unknown, linkCleanupPending = links,
                        route = if (links) Route.CleanupPending else Route.Missing,
                    ))
                }
                e2ee.revokeRelationship(relationship.relationshipId)
                Admission.Accepted(Unit)
            } catch (e: Exception) {
                Admission.Rejected(toChatError(e))
            }
        }

    private fun sessionsFor(sessions: List<PairingSession>, relationshipId: RelationshipId): List<PairingSession> =
        sessions.filter {
            it.relationshipId == relationshipId || it.isPending() && committedRelationship(it) == relationshipId
        }

    /** A row that may be readable later might hold the approval that explains this trust. */
    private fun transientlyUnreadable(): PairingSessionUnreadableException? =
        store.scan().unreadable.firstOrNull { it.reason == UnreadableSession.Unavailable }

    // ========================================================================
    // Recovery
    // ========================================================================

    /**
     * Recover durable pending/partial pairing state on restart. Re-inspects each pending session's
     * artifact, marks expired/invalid sessions terminal, and returns sessions whose trust/route
     * binding is still valid for the user to resume or discard. Transient key/storage/clock
     * failures are not expiry: the session stays pending and is reported in
     * [PairingRecovery.deferred]. Rows that cannot be read are reported, never omitted.
     */
    fun recoverPending(): PairingRecovery = synchronized(lock) {
        val now = clock.nowMillis()
        val scan = store.scan()
        val recovered = mutableListOf<PairingSession>()
        val deferred = mutableListOf<SessionId>()
        for (session in scan.sessions.filter { it.isPending() }) {
            val committed = try {
                isCommitted(session)
            } catch (_: Exception) {
                deferred.add(session.id)
                continue
            }
            if (committed) {
                // Trust exists; the user repeats the approval to finish the record.
                recovered.add(session)
                continue
            }
            if (session.isExpired(now)) {
                try {
                    expire(session, now)
                } catch (_: Exception) {
                    deferred.add(session.id)
                }
                continue
            }
            // Re-inspect to confirm the artifact is still valid and binding unchanged.
            val text = session.invitationText ?: session.responseText
            if (text == null) {
                recovered.add(session)
                continue
            }
            try {
                e2ee.inspectArtifact(text)
                recovered.add(session)
            } catch (e: Exception) {
                if (!shouldMarkExpired(e)) {
                    deferred.add(session.id)
                    continue
                }
                try {
                    expire(session, now)
                } catch (_: Exception) {
                    deferred.add(session.id)
                }
            }
        }
        // Read again: expiry above can add link cleanup.
        val after = store.scan()
        return PairingRecovery(
            recovered, deferred, after.unreadable, quarantined = after.quarantined,
            routePending = after.sessions.filter { it.needsRoute() },
            cleanupPending = after.sessions.filter { it.needsCleanup() },
            // A link a later repair adopted is in use, not left over.
            retainedLinkIds = after.sessions.flatMap { it.retainedLinkIds }
                .filterNot { hasRouteRow(it, activeOnly = true) }.toSet(),
            linkMayRemain = after.sessions.filter { it.linkMayRemain }.map { it.id },
        )
    }

    /** Permanent inspection failures mark the session expired; transient key/storage/clock failures do not. */
    private fun shouldMarkExpired(e: Throwable): Boolean = when (e) {
        is E2eeException -> e.category !in setOf(
            ErrorCategory.STORAGE_FAILURE, ErrorCategory.KEY_UNAVAILABLE, ErrorCategory.CLOCK_UNRELIABLE
        )
        else -> true
    }

    // ========================================================================
    // Quarantine
    // ========================================================================

    /**
     * The user's explicit decision to set aside one permanently unreadable row, named by
     * [PairingSessionUnreadableException.rowId]. The row is neither changed nor deleted, and trust
     * it may have claimed is never revoked automatically. A row that may become readable again is
     * refused. Repeating this returns the original record.
     */
    fun quarantineSession(rowId: String): Admission<QuarantinedSession> = setAside(rowId, null)

    /**
     * The separate, explicit decision for a row reported with
     * [PairingSessionUnreadableException.keyMissingConfirmed]: its protection key has repeatedly
     * not been found. Call only after the user was told what [LostKeyConsequence] states. Refused
     * while the key is not confirmed missing or the row fails for any other temporary reason.
     * Nothing calls this automatically.
     */
    fun quarantineLostKeySession(rowId: String, consequence: LostKeyConsequence): Admission<QuarantinedSession> =
        setAside(rowId, consequence)

    private fun setAside(rowId: String, lostKey: LostKeyConsequence?): Admission<QuarantinedSession> = synchronized(lock) {
        try {
            val relationships = e2ee.relationships().map { it.relationshipId.toHex() }.toSet()
            when (val outcome = store.quarantine(rowId, relationships, clock.nowMillis(), lostKey)) {
                is QuarantineOutcome.Quarantined -> Admission.Accepted(outcome.record)
                is QuarantineOutcome.Unavailable -> Admission.Rejected(toChatError(outcome.cause))
                QuarantineOutcome.NotFound -> Admission.Rejected(notFound())
                QuarantineOutcome.Readable ->
                    Admission.Rejected(wrong(ErrorCode.Invalid, "session is readable"))
            }
        } catch (e: Exception) {
            Admission.Rejected(toChatError(e))
        }
    }

    /**
     * The row identifiers [quarantineLostSessionKey] would set aside now. Show their count before
     * asking and pass the set back. Empty means there is nothing to decide.
     */
    fun lostSessionKeyPairings(): Admission<Set<String>> = synchronized(lock) {
        try {
            Admission.Accepted(store.lostKeyRows())
        } catch (e: Exception) {
            Admission.Rejected(toChatError(e))
        }
    }

    /**
     * The user's one explicit decision for every pairing whose session key is confirmed missing or
     * invalidated. Call only after the user was told how many are affected and what
     * [LostKeyConsequence] states. Refused without change unless exactly [rowIds] still qualify, so
     * the user's consent never covers a row that was not counted. Rows are kept and no key is deleted. Nothing calls this
     * automatically.
     */
    fun quarantineLostSessionKey(
        rowIds: Set<String>,
        consequence: LostKeyConsequence,
    ): Admission<List<QuarantinedSession>> = synchronized(lock) {
            try {
                val relationships = e2ee.relationships().map { it.relationshipId.toHex() }.toSet()
                val records = store.quarantineLostKey(rowIds, relationships, clock.nowMillis(), consequence)
                if (records.isNotEmpty()) {
                    Admission.Accepted(records)
                } else {
                    Admission.Rejected(
                        transientlyUnreadable()?.let { toChatError(it) }
                            ?: wrong(ErrorCode.Invalid, "lost-key rows changed or none"),
                    )
                }
            } catch (e: Exception) {
                Admission.Rejected(toChatError(e))
            }
        }

    fun session(sessionId: SessionId): PairingSession? = store.load(sessionId)
    fun view(sessionId: SessionId): PairingView? = store.load(sessionId)?.let { session ->
        val published = session.relationshipId?.let { relationshipIsPublished(session, it) } == true
        session.toView().copy(published = published)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private val localIdentityId: String
        get() = e2ee.fingerprintHex()

    private fun PairingArtifact.e2eeArtifactText(): String = when (this) {
        is PairingArtifact.Invitation ->
            e2eeArtifact ?: throw PairingArtifactException("invitation missing e2ee_artifact")
        is PairingArtifact.Response -> e2eeArtifact ?: throw PairingArtifactException("response missing e2ee_artifact")
    }

    private fun routeOf(artifact: PairingArtifact): RouteSection? = when (artifact) {
        is PairingArtifact.Invitation -> artifact.route
        is PairingArtifact.Response -> artifact.route
    }

    private fun displayNameOf(artifact: PairingArtifact): String? = when (artifact) {
        is PairingArtifact.Invitation -> artifact.displayName
        is PairingArtifact.Response -> artifact.displayName
    }

    private fun toChatError(e: Throwable): ChatError = when (e) {
        is PairingSessionUnreadableException -> when (e.reason) {
            UnreadableSession.Unavailable -> wrong(
                ErrorCode.KeyUnavailable, "pairing state temporarily unavailable", !e.keyMissingConfirmed,
                if (e.keyMissingConfirmed) NextAction.Review else NextAction.Retry,
            )
            UnreadableSession.KeyRejected, UnreadableSession.Corrupt, UnreadableSession.KeyMissing ->
                wrong(ErrorCode.StorageUnavailable, "pairing state unreadable", false, NextAction.Review)
        }
        is PairingSessionKeyException -> wrong(
            ErrorCode.KeyUnavailable, "pairing key unavailable", !e.resolutionNeeded,
            if (e.resolutionNeeded) NextAction.Review else NextAction.Retry,
        )
        is KeyUnavailableException -> if (e.permanent) {
            wrong(ErrorCode.IdentityLost, "identity unavailable", false, NextAction.None)
        } else {
            wrong(ErrorCode.KeyUnavailable, "key storage temporarily unavailable", true, NextAction.Retry)
        }
        is StoreException -> wrong(ErrorCode.StorageUnavailable, "storage unavailable", true, NextAction.Retry)
        else -> {
            val category = if (e is E2eeException) e.category else ErrorCategory.APPLICATION_FAILURE
            when (category) {
                ErrorCategory.PAIRING_EXPIRED -> expired()
                ErrorCategory.PAIRING_CANCELLED -> declined()
                ErrorCategory.APPROVAL_MISMATCH, ErrorCategory.PAIRING_CONFLICT, ErrorCategory.SELF_PAIRING,
                ErrorCategory.INVALID_SIGNATURE, ErrorCategory.INVALID_KEY, ErrorCategory.UNKNOWN_INVITATION,
                ErrorCategory.KEY_REUSE, ErrorCategory.STATE_CHANGED, ErrorCategory.WRONG_RECIPIENT -> mismatch()
                ErrorCategory.CONTEXT_MISMATCH -> wrong(ErrorCode.PairingMismatch, "context mismatch")
                ErrorCategory.PAIRING_ALREADY_USED -> wrong(ErrorCode.Cancelled, "artifact already used")
                ErrorCategory.IDENTITY_UNAVAILABLE, ErrorCategory.KEY_UNAVAILABLE ->
                    wrong(ErrorCode.KeyUnavailable, "identity unavailable")
                ErrorCategory.PAYLOAD_TOO_LARGE -> wrong(ErrorCode.Oversize, "payload too large")
                ErrorCategory.UNSUPPORTED_VERSION, ErrorCategory.UNSUPPORTED_PROFILE ->
                    wrong(ErrorCode.Unsupported, "unsupported artifact")
                ErrorCategory.STORAGE_FAILURE -> wrong(ErrorCode.StorageUnavailable, "storage failure")
                ErrorCategory.IDENTITY_NOT_INITIALIZED -> wrong(ErrorCode.SetupRequired, "identity not initialized")
                ErrorCategory.CLOCK_UNRELIABLE -> wrong(ErrorCode.ClockChanged, "clock unreliable")
                ErrorCategory.LIMIT_EXCEEDED -> wrong(ErrorCode.Invalid, "limit exceeded")
                ErrorCategory.UNKNOWN_PEER, ErrorCategory.PEER_REVOKED ->
                    wrong(ErrorCode.ReplacementRequired, "peer unknown or revoked")
                else -> wrong(ErrorCode.Invalid, e.message ?: "pairing failed")
            }
        }
    }

    private fun wrong(code: ErrorCode, message: String): ChatError = wrong(code, message, false, NextAction.Review)
    private fun wrong(code: ErrorCode, message: String, retryable: Boolean, nextAction: NextAction): ChatError =
        ChatError(code, retryable, nextAction)
    private fun notFound(): ChatError = wrong(ErrorCode.Invalid, "session not found")
    private fun mismatch(): ChatError = wrong(ErrorCode.PairingMismatch, "artifact binding mismatch")
    private fun unsupportedRouteOnly(): ChatError =
        wrong(ErrorCode.Unsupported, "route-only pairing is disabled pending independent review")
    private fun expired(): ChatError = wrong(ErrorCode.Expired, "pairing expired", false, NextAction.None)
    private fun declined(): ChatError = wrong(ErrorCode.Cancelled, "pairing declined or cancelled", false, NextAction.None)
    private fun routeUnavailable(): ChatError =
        wrong(ErrorCode.RouteUnavailable, "route cannot be established yet", true, NextAction.RestoreRoute)
    private fun cleanupPending(): ChatError =
        wrong(ErrorCode.CleanupPending, "remote cleanup is still pending", true, NextAction.Retry)
    private fun transportError(failure: TransportFailure): ChatError = when (failure) {
        TransportFailure.Temporary -> wrong(ErrorCode.Temporary, "relay unavailable", true, NextAction.Retry)
        TransportFailure.RateLimited -> wrong(ErrorCode.RateLimited, "relay rate limited", true, NextAction.Retry)
        TransportFailure.Uncertain -> wrong(ErrorCode.Uncertain, "relay outcome unknown", true, NextAction.Retry)
        TransportFailure.Unauthorized ->
            wrong(ErrorCode.SetupRequired, "relay rejected credentials", false, NextAction.OpenSettings)
        TransportFailure.Invalid, TransportFailure.Oversize, TransportFailure.NotFound, TransportFailure.Conflict ->
            wrong(ErrorCode.RouteUnavailable, "relay refused the link", false, NextAction.RestoreRoute)
    }
    private fun staleRoute(): ChatError = wrong(ErrorCode.RouteUnavailable, "stale route operation: route/contact generation changed", false, NextAction.RestoreRoute)
}
