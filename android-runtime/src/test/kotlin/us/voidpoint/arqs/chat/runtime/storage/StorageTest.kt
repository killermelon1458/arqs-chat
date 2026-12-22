package us.voidpoint.arqs.chat.runtime.storage

import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
abstract class StorageTest {
    protected lateinit var fixture: StorageTestFixture
    protected lateinit var store: ChatStore

    @Before
    fun setUp() {
        fixture = StorageTestFixture()
        store = fixture.open()
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    protected val ownIdentity: String = StorageIds.identityHex(ByteArray(32) { 0x11 })
    protected val recipient: String = ownIdentity
    protected val peerIdentity: String = StorageIds.identityHex(ByteArray(32) { 0x22 })
    protected val otherPeerIdentity: String = StorageIds.identityHex(ByteArray(32) { 0x33 })
    protected val otherRecipientIdentity: String = StorageIds.identityHex(ByteArray(32) { 0x44 })

    protected fun installation(now: Long = 1_000L): InstallationEntity {
        val entity = InstallationEntity(
            id = 1,
            identityStatus = IdentityStatus.Available,
            enrollmentStatus = EnrollmentStatus.Active,
            displayName = "Fixture",
            avatarRef = null,
            displayNameRevision = 1L,
            appearance = Appearance.System,
            accent = null,
            sendReadReceipts = true,
            notificationPreviews = true,
            activeServerId = null,
            updatedAtMs = now,
        )
        store.inTransaction { store.installationDao().insertInstallation(entity) }
        return entity
    }

    protected fun contact(
        contactId: String = UUID.randomUUID().toString(),
        identityId: String = peerIdentity,
        conversationId: String = UUID.randomUUID().toString(),
        now: Long = 1_000L,
    ): ContactEntity {
        val conversation = ConversationEntity(
            id = conversationId,
            contactId = contactId,
            draft = null,
            draftReplyToId = null,
            unreadCount = 0,
            muted = false,
            lastMessageAtMs = null,
            updatedAtMs = now,
        )
        val entity = ContactEntity(
            id = contactId,
            identityId = identityId,
            activeIdentityId = identityId,
            relationshipId = null,
            conversationId = conversationId,
            peerName = null,
            sharedNameRevision = 0L,
            nickname = null,
            avatarRef = null,
            trust = Trust.Verified,
            blocked = false,
            muted = false,
            pairingState = PairingState.Paired,
            createdAtMs = now,
            updatedAtMs = now,
            retiredAtMs = null,
        )
        store.inTransaction {
            store.installationDao().insertConversation(conversation)
            store.installationDao().insertContact(entity)
        }
        return entity
    }

    protected fun incoming(
        messageId: String = UUID.randomUUID().toString(),
        conversationId: String,
        senderIdentityId: String = peerIdentity,
        content: String = "{\"v\":1,\"type\":\"text.v1\",\"id\":\"$messageId\"}",
        senderTimestampMs: Long = 1_000L,
        evidence: Evidence = Evidence.Queued,
        acceptedAtMs: Long = 1_000L,
        updatedAtMs: Long = 1_000L,
    ): IncomingMessage = IncomingMessage(
        messageId = messageId,
        conversationId = conversationId,
        senderIdentityId = senderIdentityId,
        direction = Direction.Incoming,
        contentType = "text.v1",
        content = content,
        contentDigest = StorageIds.sha256Hex(content),
        replyToId = null,
        senderTimestampMs = senderTimestampMs,
        evidence = evidence,
        sendStatus = null,
        retryable = false,
        failureReason = null,
        acceptedAtMs = acceptedAtMs,
        updatedAtMs = updatedAtMs,
    )

    protected fun accept(recipientIdentityId: String, message: IncomingMessage): MessageInsertion =
        store.inTransaction { store.insertMessageIfAbsent(recipientIdentityId, message) }

    protected fun outboxItem(
        id: String = UUID.randomUUID().toString(),
        conversationId: String,
        recipientIdentityId: String = ownIdentity,
        kind: OutboxKind = OutboxKind.Message,
        dedupeKey: String = id,
        payload: ByteArray? = byteArrayOf(1, 2, 3),
        contentDigest: String? = null,
        state: OutboxState = OutboxState.Pending,
        now: Long = 1_000L,
    ): OutboxItemEntity = OutboxItemEntity(
        id = id,
        kind = kind,
        conversationId = conversationId,
        recipientIdentityId = recipientIdentityId,
        routeId = null,
        relationshipId = null,
        generation = 1L,
        dedupeKey = dedupeKey,
        payload = payload,
        contentDigest = contentDigest,
        state = state,
        attemptCount = 0,
        nextAttemptAtMs = null,
        lastError = null,
        terminalReason = null,
        createdAtMs = now,
        updatedAtMs = now,
    )

    protected fun insertOutbox(item: OutboxItemEntity) {
        store.inTransaction { store.outboxDao().insertOutbox(item) }
    }

    protected fun attempt(
        outboxId: String,
        attemptNumber: Int = 1,
        packetId: String = UUID.randomUUID().toString(),
        envelope: ByteArray = byteArrayOf(4, 5, 6),
        now: Long = 1_000L,
        evidence: Evidence? = null,
        terminal: Boolean = false,
    ): OutboxAttemptEntity = OutboxAttemptEntity(
        outboxId = outboxId,
        attemptNumber = attemptNumber,
        packetId = packetId,
        envelope = envelope,
        serializedSubmission = "{\"packetId\":\"$packetId\"}",
        submittedAtMs = now,
        acceptanceEvidence = evidence,
        errorCode = null,
        errorMessage = null,
        terminal = terminal,
    )

    protected fun insertAttempt(entity: OutboxAttemptEntity) {
        store.inTransaction { store.outboxDao().insertAttempt(entity) }
    }

    protected fun receiptIntent(
        id: String = UUID.randomUUID().toString(),
        recipientIdentityId: String = ownIdentity,
        kind: ReceiptKind = ReceiptKind.Delivered,
        targetMessageId: String = UUID.randomUUID().toString(),
        conversationId: String,
        now: Long = 1_000L,
    ): ReceiptIntentEntity = ReceiptIntentEntity(
        id = id,
        recipientIdentityId = recipientIdentityId,
        kind = kind,
        targetMessageId = targetMessageId,
        conversationId = conversationId,
        state = ReceiptState.Pending,
        attemptCount = 0,
        nextAttemptAtMs = null,
        lastError = null,
        terminalReason = null,
        createdAtMs = now,
        updatedAtMs = now,
    )

    protected fun insertReceiptIntent(entity: ReceiptIntentEntity) {
        store.inTransaction { store.outboxDao().insertReceiptIntent(entity) }
    }

    protected fun quarantine(
        id: String = UUID.randomUUID().toString(),
        envelope: ByteArray = ByteArray(32) { it.toByte() },
        contactId: String? = null,
        relationshipId: String? = null,
        receivedAtMs: Long = 1_000L,
        deadlineMs: Long = 10_000L,
        state: QuarantineState = QuarantineState.Pending,
        terminal: Boolean = false,
    ): QuarantineEntity = QuarantineEntity(
        id = id,
        envelope = envelope,
        sizeBytes = envelope.size,
        contactId = contactId,
        relationshipId = relationshipId,
        receivedAtMs = receivedAtMs,
        deadlineMs = deadlineMs,
        state = state,
        terminal = terminal,
        processedAtMs = null,
        lastError = null,
    )

    protected fun insertQuarantine(entity: QuarantineEntity, now: Long = 1_000L): QuarantineEntity =
        store.inTransaction { store.addQuarantine(entity, now) }

    protected fun cleanupTask(
        id: String = UUID.randomUUID().toString(),
        type: CleanupType = CleanupType.QuarantineCleanup,
        targetKind: String = "quarantine",
        targetId: String = UUID.randomUUID().toString(),
        state: CleanupState = CleanupState.Pending,
        now: Long = 1_000L,
    ): CleanupTaskEntity = CleanupTaskEntity(
        id = id,
        type = type,
        targetKind = targetKind,
        targetId = targetId,
        state = state,
        attemptCount = 0,
        nextAttemptAtMs = null,
        lastError = null,
        terminalReason = null,
        createdAtMs = now,
        updatedAtMs = now,
    )

    protected fun insertCleanupTask(entity: CleanupTaskEntity) {
        store.inTransaction { store.transportDao().insertCleanupTask(entity) }
    }

    protected fun server(
        id: Int = 1,
        origin: String = "https://chat.example",
        active: Boolean = true,
        now: Long = 1_000L,
    ): ServerEntity {
        val entity = ServerEntity(
            id = id,
            origin = origin,
            enrollmentMode = ServerEnrollmentMode.Public,
            enrollmentState = ServerState.Active,
            credentialRef = "keystore:server-reference",
            nodeEndpoint = "wss://node.example",
            defaultEndpoint = origin,
            activeKey = if (active) origin else null,
            createdAtMs = now,
            updatedAtMs = now,
            retiredAtMs = null,
        )
        store.inTransaction { store.transportDao().insertServer(entity) }
        return entity
    }

    protected fun route(
        id: String = UUID.randomUUID().toString(),
        linkId: String = UUID.randomUUID().toString(),
        contactId: String,
        serverId: Int = 1,
        now: Long = 1_000L,
        active: Boolean = true,
    ): RouteEntity {
        val entity = RouteEntity(
            id = id,
            linkId = linkId,
            contactId = contactId,
            serverId = serverId,
            localEndpoint = "local://$id",
            remoteEndpoint = "remote://$linkId",
            status = RouteState.Active,
            generation = 1L,
            activeKey = if (active) contactId else null,
            createdAtMs = now,
            updatedAtMs = now,
            retiredAtMs = null,
        )
        store.inTransaction { store.transportDao().insertRoute(entity) }
        return entity
    }
}