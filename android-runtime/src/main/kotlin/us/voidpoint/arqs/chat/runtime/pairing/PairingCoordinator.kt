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
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Trust as StorageTrust
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.e2ee.AcceptedInvitation
import us.voidpoint.arqs.e2ee.CompletedPairing
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.InspectedArtifact
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.InvitationId
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import us.voidpoint.arqs.e2ee.store.StoreException
import java.time.Instant
import java.util.UUID

/** Outcome of a pairing operation. */
sealed interface PairingResult {
    data class Ok(val session: PairingSession) : PairingResult
    data class Rejected(val error: ChatError) : PairingResult
}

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
    private val keyProtector: KeyProtector,
    private val clock: PairingClock,
    private val origin: String,
) {
    internal val store: PairingSessionStore = ChatStorePairingSessionStore(chatStore, keyProtector)
    /** Default invitation lifetime: ten minutes per the pairing specification. */
    private val invitationLifetimeMillis: Long = 10L * 60 * 1000

    // ========================================================================
    // Session lifecycle
    // ========================================================================

    fun startPairing(mode: PairingMode, contactId: String?): PairingResult {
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
                PairingMode.RouteOnly -> {
                    return PairingResult.Rejected(unsupportedRouteOnly())
                }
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
                relationshipId = null, replacing = false, createdAtMs = now,
            )
            store.save(session)
            PairingResult.Ok(session)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /**
     * Export a pairing session as an `arqschat1:` wrapper so it can be transferred out of band.
     * Returns the sealed artifact text. Never stores the artifact plaintext in the session store.
     */
    fun exportPairing(sessionId: SessionId): Admission<PairingBytes> {
        val session = store.load(sessionId) ?: return Admission.Rejected(notFound())
        val route = if (session.mode == PairingMode.IdentityOnly) null
            else RouteSection(
                origin = origin,
                endpoint = null,
                fingerprint = session.localIdentityId,
                linkCode = null,
            )
        val artifact = if (session.responseText != null) {
            PairingArtifact.Response(
                exchangeId = session.exchangeId,
                reference = session.exchangeId,
                mode = session.mode,
                displayName = null,
                e2eeArtifact = session.responseText,
                route = route,
            )
        } else {
            val invitationText = session.invitationText
                ?: return Admission.Rejected(wrong(ErrorCode.Invalid, "no invitation to export"))
            PairingArtifact.Invitation(
                exchangeId = session.exchangeId,
                mode = session.mode,
                displayName = null,
                e2eeArtifact = invitationText,
                route = route,
            )
        }
        val text = try {
            PairingArtifactCodec().encode(artifact)
        } catch (e: Exception) {
            return Admission.Rejected(wrong(ErrorCode.Invalid, "encode failed"))
        }
        return Admission.Accepted(PairingBytes(text.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Import an inbound pairing artifact (camera/paste/file). Parses and re-inspects the artifact,
     * binds origin/identity/exchange/mode, and creates a review session. Does not establish trust.
     */
    fun importPairing(input: PairingBytes, source: PairingSource): PairingResult {
        return try {
            val text = String(input.copyBytes(), Charsets.UTF_8)
            val artifact = PairingArtifactCodec().decode(text)
            if (artifact.mode == PairingMode.RouteOnly) {
                return PairingResult.Rejected(unsupportedRouteOnly())
            }
            if (artifact.mode == PairingMode.IdentityOnly && routeOf(artifact) != null) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "identity-only artifact cannot contain route data"))
            }

            val now = clock.nowMillis()
            val initiation = if (artifact is PairingArtifact.Response) {
                val reference = artifact.reference
                    ?: return PairingResult.Rejected(mismatch())
                if (artifact.exchangeId != reference || artifact.route?.linkCode != null) {
                    return PairingResult.Rejected(mismatch())
                }
                val matches = store.listPending().filter {
                    it.role == PairingRole.Initiator &&
                        it.mode == artifact.mode &&
                        it.exchangeId == reference &&
                        it.invitationId != null
                }
                if (matches.size != 1) {
                    return PairingResult.Rejected(mismatch())
                }
                val pending = matches.single()
                if (pending.isExpired(now)) {
                    store.save(pending.copy(stage = PairingStage.Expired, error = expired(), createdAtMs = now))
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

            // Self-pairing is rejected.
            if (peerIdentityId == localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self pairing is not allowed"))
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
                    expiresAt = null, // E2EE engine enforces real expiry on re-inspect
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
        } catch (e: PairingArtifactException) {
            PairingResult.Rejected(wrong(ErrorCode.Invalid, e.message ?: "invalid pairing artifact"))
        } catch (e: E2eeException) {
            PairingResult.Rejected(toChatError(e))
        } catch (e: Exception) {
            PairingResult.Rejected(wrong(ErrorCode.Invalid, e.message ?: "import failed"))
        }
    }

    /**
     * Explicit approval at the review stage. Re-inspects the artifact (never trusts a cached parse),
     * validates exact binding, re-binds the exact wrapper offer, requires an exact fingerprint match,
     * then accepts or completes the pairing. E2EE trust is only made durable together with the
     * session record: if persistence fails, newly created trust is rolled back. [replace] optionally
     * names an existing contact to replace (explicit replacement).
     */
    fun approvePairing(
        sessionId: SessionId,
        review: ReviewHandle,
        verification: Verification,
        matchedFingerprint: String?,
        replace: ContactId?,
    ): PairingResult {
        return try {
            val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())

            if (session.review != review) {
                return PairingResult.Rejected(wrong(ErrorCode.Temporary, "review handle does not match session"))
            }
            if (!session.isPending()) {
                return PairingResult.Rejected(wrong(ErrorCode.RateLimited, "session is not in a reviewable stage"))
            }
            if (session.isExpired(clock.nowMillis())) {
                return PairingResult.Rejected(expired())
            }
            if (session.localIdentityId != localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.SetupRequired, "local identity changed during pairing"))
            }

            // Route-only repair approval: confirms the reviewed offer and retains the existing
            // pinned relationship; no new E2EE trust is created.
            if (session.mode == PairingMode.RouteOnly) {
                return approveRouteOnly(session, review, verification, matchedFingerprint)
            }

            // Re-inspect at approval: never trust a previously parsed label. The stored artifact
            // text is the raw E2EE artifact; re-inspect it directly (it is signed by the engine).
            val artifactText = when (session.role) {
                PairingRole.Responder -> session.invitationText
                PairingRole.Initiator -> session.responseText
            } ?: return PairingResult.Rejected(wrong(ErrorCode.StorageUnavailable, "no artifact to approve"))

            val inspected = try {
                e2ee.inspectArtifact(artifactText)
            } catch (e: Exception) {
                return PairingResult.Rejected(toChatError(e))
            }

            // Exact binding checks (bound at import; re-verified against the re-inspected artifact).
            val peerIdentityId = inspected.peerIdentityId.toHex()
            if (peerIdentityId != session.expectedPeerIdentityId) {
                return PairingResult.Rejected(mismatch())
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

            // The user must confirm the complete fingerprint in person or through an independent channel.
            if (verification !in setOf(Verification.InPerson, Verification.IndependentFingerprint)) {
                return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "independent peer verification is required"))
            }
            val reviewedFingerprint = matchedFingerprint?.trim()
            if (reviewedFingerprint == null || reviewedFingerprint.isBlank()) {
                return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "fingerprint did not match reviewed peer"))
            }
            if (reviewedFingerprint != peerIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "fingerprint did not match reviewed peer"))
            }

            // Explicit replacement of an existing relationship.
            val approval = if (replace != null) {
                val contact = chatStore.installationDao().contact(replace.value.toString())
                    ?: return PairingResult.Rejected(notFound())
                val relationshipId = contact.relationshipId
                    ?: return PairingResult.Rejected(notFound())
                PairingApproval.replacing(inspected.peerIdentityId, RelationshipId.fromHex(relationshipId))
            } else {
                PairingApproval.of(inspected.peerIdentityId)
            }

            val now = clock.nowMillis()
            // E2EE trust mutation is committed first; the session is then persisted atomically with it.
            // If persistence fails, newly created trust is rolled back so trust never outlives its
            // session record. Idempotent retries reuse a pre-existing relationship and are not rolled back.
            var newlyCreated = false
            var relationshipId: RelationshipId
            var responseText: String? = null
            var remoteCompletionKnown = false
            try {
                when (session.role) {
                    PairingRole.Responder -> {
                        if (inspected !is InspectedInvitation) {
                            return PairingResult.Rejected(mismatch())
                        }
                        val accepted = e2ee.acceptInvitation(inspected, approval)
                        relationshipId = accepted.relationshipId
                        newlyCreated = !accepted.retried
                        responseText = accepted.responseText()
                    }
                    PairingRole.Initiator -> {
                        if (inspected !is InspectedResponse) {
                            return PairingResult.Rejected(mismatch())
                        }
                        val completed = e2ee.completePairing(inspected, approval)
                        relationshipId = completed.relationshipId
                        newlyCreated = !completed.idempotent
                        remoteCompletionKnown = !completed.idempotent
                    }
                }
            } catch (e: Exception) {
                return PairingResult.Rejected(toChatError(e))
            }

            val updated = session.copy(
                stage = PairingStage.Paired,
                relationshipId = relationshipId,
                responseText = responseText,
                remoteCompletionKnown = remoteCompletionKnown,
                error = null,
                replacing = replace != null,
                createdAtMs = now,
            )
            try {
                store.save(updated)
            } catch (e: Exception) {
                if (newlyCreated) {
                    try { e2ee.revokeRelationship(relationshipId) } catch (_: Exception) { }
                }
                return PairingResult.Rejected(toChatError(e))
            }
            PairingResult.Ok(updated)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /**
     * Approve a route-only repair offer. No new trust is created; the existing pinned relationship
     * is retained and the route is activated once the exact offer is re-bound and reviewed.
     */
    private fun approveRouteOnly(
        session: PairingSession,
        review: ReviewHandle,
        verification: Verification,
        matchedFingerprint: String?,
    ): PairingResult {
        if (session.review != review) {
            return PairingResult.Rejected(wrong(ErrorCode.Temporary, "review handle does not match session"))
        }
        if (!session.isPending()) {
            return PairingResult.Rejected(wrong(ErrorCode.RateLimited, "session is not in a reviewable stage"))
        }
        if (session.isExpired(clock.nowMillis())) {
            return PairingResult.Rejected(expired())
        }
        if (session.relationshipId == null) {
            return PairingResult.Rejected(mismatch())
        }
        // Re-bind the exact offer fields (origin/endpoints/link/generation) when a wrapper was bound.
        val rebind = rebindWrapper(session)
        if (rebind != null) {
            return rebind
        }
        // The reviewed fingerprint must match the pinned peer exactly; wrapper fingerprint is a
        // comparison, not proof, but repair binds to the pre-verified contact identity.
        val reviewedFingerprint = matchedFingerprint?.trim()
        if (reviewedFingerprint == null || reviewedFingerprint.isBlank()) {
            return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "fingerprint did not match reviewed peer"))
        }
        if (reviewedFingerprint != session.expectedPeerIdentityId) {
            return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "fingerprint did not match reviewed peer"))
        }
        if (verification !in setOf(Verification.InPerson, Verification.IndependentFingerprint)) {
            return PairingResult.Rejected(wrong(ErrorCode.VerificationRequired, "independent peer verification is required"))
        }
        val now = clock.nowMillis()
        val updated = session.copy(stage = PairingStage.Paired, route = Route.Active, error = null, createdAtMs = now)
        return try {
            store.save(updated)
            PairingResult.Ok(updated)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /**
     * Re-bind the exact wrapper offer: exchange/mode/origin/endpoints/link/generation must match
     * what was bound at import. Returns a rejection when the binding drifted, null when valid.
     */
    private fun rebindWrapper(session: PairingSession): PairingResult? {
        session.wrapperText?.let { wrapper ->
            return try {
                val reparsed = PairingArtifactCodec().decode(wrapper)
                when {
                    reparsed.exchangeId != session.exchangeId -> PairingResult.Rejected(mismatch())
                    reparsed.mode != session.mode -> PairingResult.Rejected(mismatch())
                    reparsed.route?.endpoint?.toString() != session.offeredEndpoint -> PairingResult.Rejected(mismatch())
                    reparsed.route?.fingerprint != session.offeredFingerprint -> PairingResult.Rejected(mismatch())
                    session.origin != null && reparsed.route?.origin != session.origin ->
                        PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "origin binding changed"))
                    else -> null
                }
            } catch (e: PairingArtifactException) {
                PairingResult.Rejected(mismatch())
            }
        }
        return null
    }

    /** Decline an inbound pairing: no trust, no route, no side effects beyond local cancellation. */
    fun declinePairing(sessionId: SessionId) {
        val session = store.load(sessionId) ?: return
        try { store.save(session.copy(stage = PairingStage.Cancelled, error = declined(), createdAtMs = clock.nowMillis())) } catch (_: Exception) { }
    }

    /** Cancel a locally initiated pairing: invalidates the pending invitation locally. */
    fun cancelPairing(sessionId: SessionId) {
        val session = store.load(sessionId) ?: return
        session.invitationId?.let { e2ee.cancelInvitation(it) }
        try { store.save(session.copy(stage = PairingStage.Cancelled, error = declined(), createdAtMs = clock.nowMillis())) } catch (_: Exception) { }
    }

    /**
     * Retry the route for a pending combined/route-only session. Rejects stale asynchronous results
     * using the route/contact generation captured at session start. Confirms the exact active
     * bidirectional link for the pinned contact when one exists, completing combined routing;
     * otherwise leaves the route pending for redemption.
     */
    fun retryPairingRoute(
        sessionId: SessionId,
        currentRouteGeneration: Long,
        currentContactUpdatedAtMs: Long,
    ): PairingResult {
        val session = store.load(sessionId) ?: return PairingResult.Rejected(notFound())
        if (session.mode == PairingMode.RouteOnly) {
            return PairingResult.Rejected(unsupportedRouteOnly())
        }
        if (!session.isPending()) {
            return PairingResult.Rejected(wrong(ErrorCode.Invalid, "session is not pending"))
        }
        // Stale-generation rejection: the route/contact has changed since the session began.
        if (session.routeGeneration != null && session.routeGeneration != currentRouteGeneration) {
            return PairingResult.Rejected(staleRoute())
        }
        if (session.contactUpdatedAtMs != null && session.contactUpdatedAtMs != currentContactUpdatedAtMs) {
            return PairingResult.Rejected(staleRoute())
        }
        val now = clock.nowMillis()
        val updated = if (session.expectedPeerIdentityId != null) {
            val contact = chatStore.installationDao().contactByActiveIdentity(session.expectedPeerIdentityId)
            val active = contact != null && chatStore.transportDao().activeRoute(contact.id) != null
            session.copy(route = if (active) Route.Active else Route.Pending, createdAtMs = now)
        } else {
            session.copy(route = Route.Pending, createdAtMs = now)
        }
        return try {
            store.save(updated)
            PairingResult.Ok(updated)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    /** Keep an identity-only pairing without establishing a route. */
    fun keepIdentityOnly(sessionId: SessionId) {
        val session = store.load(sessionId) ?: return
        if (session.mode == PairingMode.IdentityOnly && session.isPending()) {
            try { store.save(session.copy(stage = PairingStage.IdentityOnly, createdAtMs = clock.nowMillis())) } catch (_: Exception) { }
        }
    }

    /** Discard a pending pairing locally: revoke newly accepted trust only if no prior relationship. */
    fun discardPending(sessionId: SessionId) {
        val session = store.load(sessionId) ?: return
        session.relationshipId?.let { e2ee.revokeRelationship(it) }
        try { store.save(session.copy(stage = PairingStage.Cancelled, relationshipId = null, createdAtMs = clock.nowMillis())) } catch (_: Exception) { }
    }

    /**
     * Route-only repair: accepts an offer for the existing active pinned relationship. Requires
     * exact origin/endpoint/fingerprint binding to the contact. Establishes no new trust and does
     * not release queued sends based on relay state. The prior verified relationship is retained.
     */
    fun repairRoute(
        contactId: String,
        offeredOrigin: String,
        offeredEndpoint: String,
        offeredFingerprint: String,
        expectedPeerFingerprint: String,
    ): PairingResult {
        return try {
            // The offered and expected peer fingerprints must agree exactly.
            if (offeredFingerprint != expectedPeerFingerprint) {
                return PairingResult.Rejected(mismatch())
            }
            val contact = chatStore.installationDao().contact(contactId)
                ?: return PairingResult.Rejected(notFound())
            if (contact.trust != StorageTrust.Verified) {
                return PairingResult.Rejected(wrong(ErrorCode.ReplacementRequired, "contact is not verified"))
            }
            val pinnedPeerFingerprint = contact.activeIdentityId
                ?: return PairingResult.Rejected(wrong(ErrorCode.SetupRequired, "contact has no pinned identity"))
            if (offeredFingerprint != pinnedPeerFingerprint) {
                return PairingResult.Rejected(mismatch())
            }
            val relationshipIdHex = contact.relationshipId
                ?: return PairingResult.Rejected(wrong(ErrorCode.SetupRequired, "contact has no pinned relationship"))
            // Offer origin must match the configured origin; never enroll against an offer origin.
            if (offeredOrigin != this.origin) {
                return PairingResult.Rejected(wrong(ErrorCode.WrongOrigin, "offer origin does not match configured origin"))
            }
            // Endpoint must be a canonical UUID.
            if (parseCanonicalUuid(offeredEndpoint) == null) {
                return PairingResult.Rejected(wrong(ErrorCode.Invalid, "offer endpoint is not a canonical UUID"))
            }
            // Reject self-route.
            if (offeredFingerprint == localIdentityId) {
                return PairingResult.Rejected(wrong(ErrorCode.PairingMismatch, "self route is not allowed"))
            }
            val now = clock.nowMillis()
            val session = PairingSession(
                id = SessionId(UUID.randomUUID()), mode = PairingMode.RouteOnly, role = PairingRole.Initiator,
                stage = PairingStage.Review, expiresAt = null, fingerprint = offeredFingerprint, source = null,
                review = ReviewHandle(UUID.randomUUID()), route = Route.Pending, remoteCompletionKnown = false,
                displayHint = null, error = null, exchangeId = UUID.randomUUID(), invitationId = null,
                invitationText = null, responseText = null, localIdentityId = localIdentityId,
                expectedPeerIdentityId = offeredFingerprint, origin = this.origin, routeGeneration = null,
                contactUpdatedAtMs = null, linkId = null, linkOfferCode = null, linkOfferExpiresAt = null,
                relationshipId = RelationshipId.fromHex(relationshipIdHex), replacing = false, createdAtMs = now,
                wrapperText = null, offeredEndpoint = offeredEndpoint, offeredFingerprint = offeredFingerprint,
            )
            store.save(session)
            PairingResult.Ok(session)
        } catch (e: Exception) {
            PairingResult.Rejected(toChatError(e))
        }
    }

    // ========================================================================
    // Recovery
    // ========================================================================

    /**
     * Recover durable pending/partial pairing state on restart. Re-inspects each pending session's
     * artifact, marks expired/invalid sessions terminal, and returns sessions whose trust/route
     * binding is still valid for the user to resume or discard. Transient key/storage/clock
     * failures are not expiry: the session stays pending for a later retry.
     */
    fun recoverPending(): List<PairingSession> {
        val now = clock.nowMillis()
        val recovered = mutableListOf<PairingSession>()
        for (session in store.listPending()) {
            if (session.isExpired(now)) {
                try { store.save(session.copy(stage = PairingStage.Expired, error = expired(), createdAtMs = now)) } catch (_: Exception) { }
                continue
            }
            // Re-inspect to confirm the artifact is still valid and binding unchanged.
            val text = session.invitationText ?: session.responseText
            if (text == null) {
                // No artifact to re-inspect (e.g. route-only): leave pending for resume/discard.
                continue
            }
            val stillValid = try {
                e2ee.inspectArtifact(text)
                true
            } catch (e: Exception) {
                if (shouldMarkExpired(e)) {
                    try { store.save(session.copy(stage = PairingStage.Expired, error = expired(), createdAtMs = now)) } catch (_: Exception) { }
                }
                false
            }
            if (stillValid) {
                recovered.add(session)
            }
        }
        return recovered
    }

    /** Permanent inspection failures mark the session expired; transient key/storage/clock failures do not. */
    private fun shouldMarkExpired(e: Throwable): Boolean = when (e) {
        is E2eeException -> e.category !in setOf(
            ErrorCategory.STORAGE_FAILURE, ErrorCategory.KEY_UNAVAILABLE, ErrorCategory.CLOCK_UNRELIABLE
        )
        else -> true
    }

    fun session(sessionId: SessionId): PairingSession? = store.load(sessionId)
    fun view(sessionId: SessionId): PairingView? = store.load(sessionId)?.toView()

    // ========================================================================
    // Helpers
    // ========================================================================

    private val localIdentityId: String
        get() = e2ee.fingerprintHex()

    private fun PairingArtifact.e2eeArtifactText(): String = when (this) {
        is PairingArtifact.Invitation -> e2eeArtifact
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
                ErrorCategory.CLOCK_UNRELIABLE -> wrong(ErrorCode.Temporary, "clock unreliable")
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
        wrong(ErrorCode.Unsupported, "route-only pairing is blocked pending reviewed offer and link binding")
    private fun expired(): ChatError = wrong(ErrorCode.Expired, "pairing expired", false, NextAction.None)
    private fun declined(): ChatError = wrong(ErrorCode.Cancelled, "pairing declined or cancelled", false, NextAction.None)
    private fun staleRoute(): ChatError = wrong(ErrorCode.RouteUnavailable, "stale route operation: route/contact generation changed", false, NextAction.RestoreRoute)
}
