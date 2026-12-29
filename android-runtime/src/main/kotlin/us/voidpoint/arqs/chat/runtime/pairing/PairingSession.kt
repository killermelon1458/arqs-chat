package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingRole
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.PairingView
import us.voidpoint.arqs.chat.contract.ReviewHandle
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.e2ee.InvitationId
import us.voidpoint.arqs.e2ee.RelationshipId
import java.time.Instant

/** Ownership of a relationship referenced by a pairing session. */
enum class RelationshipOwnership { Unknown, Owned, Borrowed }

/**
 * An explicit approval recorded before the E2EE engine is asked to act on it, so a commit that
 * the app failed to record can be recognised later.
 */
data class ApprovalIntent(
    /** Contact the user chose to replace, if any. */
    val replaceContactId: String?,
    /** Exact relationship the approval replaces, if any. */
    val replaceRelationshipId: String?,
    /** Relationship IDs that existed before this approval; none of them can be its result. */
    val priorRelationshipIds: Set<String>,
)

/**
 * Whether the peer has been heard over the approved relationship. Sessions without a value, such as
 * those saved by earlier builds, are never announced.
 */
enum class PeerConfirmation { Awaited, Confirmed, Announced }

/**
 * Durable pairing session. Holds both the contract-facing [PairingView] fields and the internal
 * binding state needed to validate, approve and complete a pairing. Trust (E2EE relationship) and
 * route (ARQS link) state are tracked separately.
 */
data class PairingSession(
    /** Session identifier. */
    val id: SessionId,
    /** Pairing mode. */
    val mode: PairingMode,
    /** Local role in the exchange. */
    val role: PairingRole,
    /** Current pairing stage. */
    val stage: PairingStage,
    /** Session expiry (wall clock). */
    val expiresAt: Instant?,
    /** Peer fingerprint being reviewed (hex). Always shown; comparing it is the user's choice. */
    val fingerprint: String?,
    /** Source of the artifact (camera, paste, file). */
    val source: PairingSource?,
    /** Review handle presented to the user. */
    val review: ReviewHandle?,
    /** Last known route state. */
    val route: Route,
    /** Whether remote completion is independently known. */
    val remoteCompletionKnown: Boolean,
    /** Display hint from the artifact. */
    val displayHint: String?,
    /** Terminal error if the session failed. */
    val error: ChatError?,
    /** E2EE exchange identifier binding invitation to response. */
    val exchangeId: java.util.UUID,
    /** E2EE invitation ID (initiator side). */
    val invitationId: InvitationId?,
    /** Exact e2ee1: artifact text (initiator creates, responder inspects). */
    val invitationText: String?,
    /** Response artifact text (responder creates, initiator completes). */
    val responseText: String?,
    /** Local identity fingerprint (hex). */
    val localIdentityId: String?,
    /** Expected peer identity fingerprint (hex). */
    val expectedPeerIdentityId: String?,
    /** Configured server origin for origin binding. */
    val origin: String?,
    /** Route generation captured at session start (stale-operation rejection). */
    val routeGeneration: Long?,
    /** Contact updated-at captured at session start (stale-operation rejection). */
    val contactUpdatedAtMs: Long?,
    /** Exact arqschat1: offer/response bytes bound at import, retained for rebind at approval. */
    val wrapperText: String? = null,
    /** Canonical route endpoint UUID offered in the wrapper (route-only/combined). */
    val offeredEndpoint: String? = null,
    /** Route fingerprint offered in the wrapper. Must equal the pinned peer; proves nothing by itself. */
    val offeredFingerprint: String? = null,
    /** Link ID from a redeemed link. */
    val linkId: String?,
    /** Link offer code (route-only / combined initiation). */
    val linkOfferCode: String?,
    /** Link offer expiry epoch seconds. */
    val linkOfferExpiresAt: Long?,
    /** Relationship established by completion (terminal). */
    val relationshipId: RelationshipId?,
    /** Whether this session represents an explicit replacement of an existing relationship. */
    val replacing: Boolean,
    /** When the session was persisted (for recovery ordering). */
    val createdAtMs: Long,
    /** Only explicitly owned relationships may be revoked by discard. */
    val relationshipOwnership: RelationshipOwnership = RelationshipOwnership.Unknown,
    /** The user kept the identity and gave up on a route for this session. */
    val routeAbandoned: Boolean = false,
    /** Set once an approval has been recorded; retained after completion. */
    val approval: ApprovalIntent? = null,
    /** Local ARQS endpoint this exchange's route is bound to. */
    val localEndpoint: String? = null,
    /** A redemption was about to be sent; an exact link found later is this session's. */
    val redeemAttempted: Boolean = false,
    /** Links that existed when the offer was issued; none of them belongs to this session. */
    val baselineLinkIds: Set<String> = emptySet(),
    /** Whether this session's offer or redemption created [linkId]. */
    val linkOwned: Boolean = false,
    /** Wrongly bound links created by this session that still need revocation. */
    val strayLinkIds: Set<String> = emptySet(),
    /** Links left unrevoked because a quarantined row may own them. */
    val retainedLinkIds: Set<String> = emptySet(),
    /** Route-only: the existing contact whose route is being repaired. */
    val contactId: String? = null,
    /** Route-only: the contact's active route row when the session began, if any. */
    val contactRouteId: String? = null,
    /** Set at approval of a combined pairing; see [PeerConfirmation]. */
    val peerConfirmation: PeerConfirmation? = null,
    /** Withdrawn, but the local invitation or owned relationship still has to be released. */
    val trustCleanupPending: Boolean = false,
    /** Route given up, but a link this session may have created still has to be revoked. */
    val linkCleanupPending: Boolean = false,
    /** Route-only: the sealed envelope this side exports (the offer, or the responder's response). */
    val sealedEnvelope: String? = null,
    /** Route-only: SHA-256 of the offer payload, which the response must name. */
    val offerDigest: String? = null,
    /** Route-only: the offer's authenticated expiry, which bounds the response's. */
    val offerExpiresAtEpochSeconds: Long? = null,
    /** Route-only: message ID and content digest of the sealed artifact the user approved. */
    val approvalMessageId: String? = null,
    val approvalDigest: String? = null,
    /** Route-only offerer: the link the authenticated response names. */
    val expectedLinkId: String? = null,
    /** When the exchange began here; unlike [createdAtMs] it never changes. */
    val startedAtMs: Long = createdAtMs,
    /**
     * Route-only: this attempt expired or was superseded, so a link its offer or redemption made
     * is left for a later repair to adopt. A disconnect, block or removal clears it.
     */
    val keepsOrphan: Boolean = false,
    /**
     * The endpoint or server this session used is no longer ours, so a link it may have made could
     * not be listed or revoked. For disclosure to the user.
     */
    val linkMayRemain: Boolean = false,
    /**
     * The server account this exchange began under, as its credential reference, which every
     * server change replaces. Null without an account then, and in sessions from earlier builds.
     */
    val accountRef: String? = null,
) {

    /** Contract-facing view of this session. */
    fun toView(): PairingView = PairingView(
        id = id,
        mode = mode,
        role = role,
        stage = stage,
        expiresAt = expiresAt,
        fingerprint = fingerprint,
        source = source,
        review = review,
        route = route,
        remoteCompletionKnown = remoteCompletionKnown,
        displayHint = displayHint,
        error = error,
        awaitingPeer = peerConfirmation == PeerConfirmation.Awaited && !routeAbandoned,
        peerConfirmed = peerConfirmation == PeerConfirmation.Confirmed ||
            peerConfirmation == PeerConfirmation.Announced,
    )

    /** Whether this session is still in a pending (non-terminal) stage. */
    fun isPending(): Boolean = stage !in listOf(PairingStage.Paired, PairingStage.Expired, PairingStage.Cancelled)

    /**
     * Identity is paired but its route is not yet established. Artifact expiry does not apply:
     * trust already exists and the route has its own offer lifetime.
     */
    fun needsRoute(): Boolean = stage == PairingStage.Paired && mode != PairingMode.IdentityOnly &&
        !routeAbandoned && (route == Route.Missing || route == Route.Pending)

    fun needsCleanup(): Boolean = trustCleanupPending || linkCleanupPending || strayLinkIds.isNotEmpty()

    /** Whether the session has expired against the clock. */
    fun isExpired(nowMillis: Long): Boolean = expiresAt != null && nowMillis >= expiresAt!!.toEpochMilli()
}
