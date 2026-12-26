package us.voidpoint.arqs.chat.runtime.security

import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.AcceptanceHandler
import us.voidpoint.arqs.e2ee.AcceptanceResult
import us.voidpoint.arqs.e2ee.CompletedPairing
import us.voidpoint.arqs.e2ee.CreatedInvitation
import us.voidpoint.arqs.e2ee.DeferredEnvelopes
import us.voidpoint.arqs.e2ee.E2ee
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.InvitationId
import us.voidpoint.arqs.e2ee.OpenResult
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.SealedMessage
import us.voidpoint.arqs.e2ee.VerifiedMessage
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.SecurityStore

/**
 * Application adapter over the pinned [E2ee] engine. One local identity, one shared Room-backed
 * [SecurityStore]. Setup initializes explicitly. Ordinary operations only load the persisted
 * identity. All methods block; call them off UI threads.
 */
class ChatE2ee(
    private val store: SecurityStore,
    private val protector: KeyProtector,
    private val context: ApplicationContext = ApplicationContext.of(APPLICATION_CONTEXT),
    private val config: E2eeConfig = E2eeConfig.defaults(),
    private val clock: E2eeClock = E2eeClock.system(),
    /** Platform identity operations; the plain engine calls when null. */
    private val identities: IdentityLifecycle? = null,
) {
    private var engine: E2ee? = null

    /** Called only by explicit first-run setup. The library refuses an existing identity. */
    @Synchronized
    fun initializeIdentity(): String {
        val created = identities?.initialize(context, config) ?: E2ee.initialize(store, protector, context, config, clock)
        engine = created
        return created.identityId.toHex()
    }

    @Synchronized
    private fun engine(): E2ee = engine ?: (identities?.load(config) ?: E2ee.load(store, protector, config, clock)).also { loaded ->
        check(loaded.context.value == context.value) { "Stored identity belongs to another application context" }
        engine = loaded
    }

    /**
     * The user's explicit reset after identity loss: every relationship is removed and a new
     * identity installed. The caller disables the application state that referred to the old one.
     */
    @Synchronized
    fun resetIdentity(): String {
        engine = null
        val created = identities?.reset(context, config) ?: E2ee.reset(store, protector, context, config, clock).engine
        engine = created
        return created.identityId.toHex()
    }

    /** Drops the loaded engine, so that the next operation loads and checks the stored identity. */
    @Synchronized
    fun unload() {
        engine = null
    }

    /** Full 32-byte local identity fingerprint (lowercase hex). */
    fun fingerprintHex(): String = engine().publicIdentity.identityId.toHex()

    fun createInvitation(lifetimeMillis: Long = config.defaultInvitationLifetimeMillis): CreatedInvitation =
        engine().createInvitation(lifetimeMillis)

    fun cancelInvitation(invitationId: InvitationId) = engine().cancelInvitation(invitationId)

    fun listInvitations() = engine().listInvitations()

    /** The user says the clock is right again. Invitations still pending are retired. */
    fun acknowledgeClockCorrection() {
        engine().acknowledgeClockCorrection()
    }

    /** Read-only strict inspection of an `e2ee1:` artifact; never establishes trust or mutates state. */
    fun inspectArtifact(text: String): us.voidpoint.arqs.e2ee.InspectedArtifact = engine().inspect(text)

    /**
     * Responder: after explicit approval of the inspected invitation, records RESPONDED + ACTIVE
     * relationship and returns the response. Throws [E2eeException] on mismatch, expiry, reuse or
     * limit failure.
     */
    fun acceptInvitation(invitation: InspectedInvitation, approval: PairingApproval): us.voidpoint.arqs.e2ee.AcceptedInvitation =
        engine().acceptInvitation(invitation, approval)

    /**
     * Initiator: after explicit approval of the inspected response, validates the pending invitation
     * and creates the ACTIVE relationship. Throws [E2eeException] on conflict, expiry or rejection.
     */
    fun completePairing(response: InspectedResponse, approval: PairingApproval): CompletedPairing =
        engine().completePairing(response, approval)

    /** Lists all relationships including REVOKED tombstones. */
    fun relationships() = engine().relationships()

    /** Immediate local revocation of a relationship (terminal). */
    fun revokeRelationship(relationshipId: RelationshipId): Boolean = engine().revokeRelationship(relationshipId)

    /** Seals a payload for an ACTIVE relationship; retain the envelope for exact retries. */
    fun seal(relationshipId: RelationshipId, payload: ByteArray): SealedMessage = engine().seal(relationshipId, payload)

    /** Authenticates an envelope; returns VERIFIED or a classified non-acceptance. Never mutates replay. */
    fun open(envelope: ByteArray): OpenResult =
        synchronized(opened) { opened[envelope] } ?: engine().open(envelope)

    /**
     * Opens [envelope] once for the callers that follow with the same array, until [forget]. Only a
     * verified result is kept; [acceptVerified] still re-checks the relationship and replay record.
     */
    fun openAhead(envelope: ByteArray) {
        val result = open(envelope)
        if (result.status != OpenResult.Status.VERIFIED) return
        synchronized(opened) {
            if (opened.size >= OPENED_AHEAD) opened.clear()
            opened[envelope] = result
        }
    }

    fun forget(envelope: ByteArray) {
        synchronized(opened) { opened.remove(envelope) }
    }

    private val opened = java.util.IdentityHashMap<ByteArray, OpenResult>()

    /**
     * Transactional replay/acceptance: inside one store transaction re-checks the relationship,
     * runs [handler] for new messages and inserts the replay record. A thrown handler rolls back
     * both writes. The inbound coordinator owns carrier disposition and ACK.
     */
    fun acceptVerified(message: VerifiedMessage, handler: AcceptanceHandler): AcceptanceResult =
        engine().acceptVerified(message, handler)

    /** Bounded custody for PAIRING_DEFERRED envelopes bound to this engine's store. */
    fun deferredEnvelopes(): DeferredEnvelopes = engine().deferredEnvelopes()

    private companion object {
        const val OPENED_AHEAD = 4
    }
}
