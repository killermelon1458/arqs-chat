package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.contract.PicturePart
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleEngine
import us.voidpoint.arqs.chat.core.lifecycle.RouteScope
import us.voidpoint.arqs.chat.core.lifecycle.RouteSessions
import us.voidpoint.arqs.chat.core.lifecycle.TrustRevoker
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.outbound.SealResult
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.outbound.RoomOutboundStore
import us.voidpoint.arqs.chat.runtime.storage.Appearance
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.InstallationEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.chat.runtime.storage.Trust

private val LOCAL = "11".repeat(32)
private val PEER = "22".repeat(32)
private val OTHER = "33".repeat(32)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class RoomLifecycleTest {
    private val fixture = StorageTestFixture()
    private lateinit var chat: ChatStore
    private val peer = Seeded("peer", PEER)
    private val other = Seeded("other", OTHER)
    private var now = 1_000_000L
    private val relay = Relay()
    private val trust = Trusts()
    private val sessions = Sessions()
    private var transports: (Int) -> TransportPort? = { relay }

    private class Seeded(val contact: String, val identity: String) {
        val conversation: UUID = UUID.randomUUID()
        val link: UUID = UUID.randomUUID()
        val route = "route-$contact"
        val relationship = "relationship-$contact"
    }

    private class Relay : TransportPort {
        val submitted = mutableListOf<CarrierPacket>()
        val revoked = mutableListOf<UUID>()
        var failure: TransportFailure? = null
        var interrupt = false
        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
            submitted += packet
            return TransportResult.Ok(SubmissionReceipt(Submission.Accepted, Instant.ofEpochSecond(900_000)))
        }

        override suspend fun revokeLink(id: UUID): TransportResult<Unit> {
            failure?.let { return TransportResult.Failed(it) }
            if (id in revoked) return TransportResult.Failed(TransportFailure.NotFound)
            revoked += id
            if (interrupt) throw CancellationException("process stopped after the relay committed")
            return TransportResult.Ok(Unit)
        }

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = error("unused")
        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = error("unused")
        override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = error("unused")
        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = error("unused")
        override suspend fun listLinks(): TransportResult<List<RouteLink>> = error("unused")
    }

    private class Trusts : TrustRevoker {
        val revoked = mutableListOf<String>()
        val active = mutableMapOf<String, List<String>>()
        var unavailable = false
        override fun revoke(relationshipId: String) {
            check(!unavailable) { "key unavailable" }
            revoked += relationshipId
        }

        override fun activeRelationships(identity: String) = active[identity].orEmpty()
    }

    private class Sessions : RouteSessions {
        val abandoned = mutableListOf<RouteScope>()
        var crash = false
        override fun abandonRoutes(scope: RouteScope, disabledAtMs: Long): Boolean {
            if (crash) throw CancellationException("process stopped before cleanup")
            abandoned += scope
            return true
        }

        override suspend fun cleanUp(scope: RouteScope) = true
    }

    @Before fun setUp() {
        chat = fixture.open()
        chat.inTransaction {
            chat.installationDao().insertInstallation(
                InstallationEntity(
                    1, IdentityStatus.Available, EnrollmentStatus.Active, "Me", null, 4, Appearance.System, null,
                    true, true, 1, 1,
                ),
            )
            insertServer(1, "https://chat.example")
            seed(peer)
            seed(other)
        }
    }

    @After fun tearDown() = fixture.close()

    private fun insertServer(id: Int, origin: String) = chat.transportDao().insertServer(
        ServerEntity(
            id, origin, ServerEnrollmentMode.Public, ServerState.Active, "ref-$id", null, null, origin, 1, 1, null,
        ),
    )

    private fun seed(s: Seeded) {
        chat.installationDao().insertContact(
            ContactEntity(
                s.contact, s.identity, s.identity, s.relationship, s.conversation.toString(), s.contact, 0, null,
                null, Trust.Verified, false, false, PairingState.Paired, 1, 1, null,
            ),
        )
        chat.installationDao().insertConversation(
            ConversationEntity(s.conversation.toString(), s.contact, "draft", null, 0, false, null, 1),
        )
        insertRoute(s, s.route, s.link, 1, 1)
    }

    private fun insertRoute(s: Seeded, id: String, link: UUID, server: Int, generation: Long) =
        chat.transportDao().insertRoute(
            RouteEntity(
                id, link.toString(), s.contact, server, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                RouteState.Active, generation, s.contact, 1, 1, null,
            ),
        )

    private fun outbound() = OutboundEngine(
        RoomOutboundStore(chat, { LOCAL }), relay, { _, payload -> SealResult.Sealed(byteArrayOf(9) + payload) },
        createChatCodec(), { now },
    )

    private fun engine(): LifecycleEngine {
        val out = outbound()
        return LifecycleEngine(
            RoomLifecycleStore(chat), trust, sessions, transports, out::abandon, out::queueProfile, { now },
        )
    }

    private fun send(s: Seeded, text: String = "hello"): UUID {
        val id = UUID.randomUUID()
        val result = outbound().send(SendText(id, ConversationId(s.conversation), text, null))
        assertEquals(Admission.Accepted(MessageId(id)), result)
        return id
    }

    private fun item(s: Seeded, id: UUID) = chat.outboxDao().outboxDedupe(s.identity, "Message", id.toString())!!
    private fun message(s: Seeded, id: UUID) = chat.messageDao().message(s.identity, LOCAL, id.toString())
    private fun contact(s: Seeded) = chat.installationDao().contact(s.contact)!!
    private fun route(id: String) = chat.transportDao().route(id)!!
    private fun <T> Admission<T>.ok() = assertTrue(toString(), this is Admission.Accepted)
    private fun <T> Admission<T>.code() = (this as Admission.Rejected).error.code

    @Test fun disconnectCommitsTheDisableBeforeAnyCleanupAndSurvivesACrash() = runBlocking {
        val id = send(peer)
        sessions.crash = true
        assertThrows(CancellationException::class.java) { engine().disconnect(peer.contact) }
        chat = fixture.reopen()

        assertNull(chat.transportDao().activeRoute(peer.contact))
        assertEquals(RouteState.CleanupPending, route(peer.route).status)
        assertEquals(Trust.Verified, contact(peer).trust)
        assertEquals(peer.identity, contact(peer).activeIdentityId)
        assertTrue(contact(peer).updatedAtMs > 1)
        assertEquals(OutboxState.Failed, item(peer, id).state)
        assertNotNull(item(peer, id).payload)
        assertEquals(SendStatus.Failed, message(peer, id)!!.sendStatus)
        assertTrue(relay.revoked.isEmpty())
        outbound().drain()
        assertTrue(relay.submitted.isEmpty())

        sessions.crash = false
        relay.failure = TransportFailure.Temporary
        assertEquals(1, engine().runCleanup())
        assertEquals(listOf<RouteScope>(RouteScope.Relationship(peer.relationship)).toSet(), sessions.abandoned.toSet())
        assertEquals(RouteState.CleanupPending, route(peer.route).status)

        chat = fixture.reopen()
        relay.failure = null
        assertEquals("not before its persisted time", 1, engine().runCleanup())
        assertTrue(relay.revoked.isEmpty())
        now += 30_000
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(peer.link), relay.revoked)
        assertEquals(RouteState.Revoked, route(peer.route).status)
        assertTrue(trust.revoked.isEmpty())
        assertNotNull("other contact untouched", chat.transportDao().activeRoute(other.contact))
    }

    /** Bytes this thread allocates while [block] runs; the measure is the JVM's own. */
    private fun allocated(block: () -> Unit): Long {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val read = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        fun now() = read.invoke(bean, Thread.currentThread().id) as Long
        val before = now()
        block()
        return now() - before
    }

    @Test fun listingAHistoryForDeletionDoesNotLoadItsTexts() {
        val text = "x".repeat(100_000)
        chat.inTransaction {
            repeat(200) {
                chat.messageDao().insertMessage(
                    MessageEntity(
                        messageId = UUID.randomUUID().toString(), conversationId = peer.conversation.toString(),
                        recipientIdentityId = LOCAL, senderIdentityId = PEER, direction = Direction.Incoming,
                        contentType = "text/plain", content = text, contentDigest = "d", replyToId = null,
                        senderTimestampMs = 1, evidence = Evidence.PeerAccepted, sendStatus = null,
                        retryable = false, failureReason = null, acceptedAtMs = 1, updatedAtMs = 1,
                    ),
                )
            }
        }
        var listed = 0
        val bytes = allocated { listed = RoomLifecycleStore(chat).history(peer.conversation.toString()).size }
        assertEquals(200, listed)
        assertTrue("allocated $bytes bytes", bytes < 8_000_000)
    }

    @Test fun aJobStillCleaningUpNeverGivesUpRoutesStartedLater() = runBlocking {
        transports = { null }
        engine().disconnect(peer.contact).ok()
        assertEquals(1, engine().runCleanup())
        now += 30_000
        engine().runCleanup()
        chat = fixture.reopen()
        engine().recover()
        assertEquals(listOf<RouteScope>(RouteScope.Relationship(peer.relationship)), sessions.abandoned)
    }

    @Test fun aCrashAfterTheRelayRevokedIsNotReportedAsPendingForever() = runBlocking {
        engine().disconnect(peer.contact).ok()
        relay.interrupt = true
        assertThrows(CancellationException::class.java) { runBlocking { engine().runCleanup() } }
        chat = fixture.reopen()
        assertEquals(RouteState.CleanupPending, route(peer.route).status)
        relay.interrupt = false
        assertEquals(0, engine().runCleanup())
        assertEquals(RouteState.Revoked, route(peer.route).status)
    }

    @Test fun refusedRevocationIsParkedUntilTheUserRetries() = runBlocking {
        engine().disconnect(peer.contact).ok()
        relay.failure = TransportFailure.Unauthorized
        assertEquals(1, engine().runCleanup())
        now += 1_000_000_000
        relay.failure = null
        assertEquals(1, engine().runCleanup())
        assertTrue(relay.revoked.isEmpty())
        assertEquals("Unauthorized", engine().pendingCleanup(peer.contact).single().error)
        engine().retryCleanup(peer.contact).ok()
        assertEquals(listOf(peer.link), relay.revoked)
    }

    @Test fun aRetiredServerWithoutAClientKeepsItsCleanupPending() = runBlocking {
        transports = { null }
        engine().disconnect(peer.contact).ok()
        assertEquals(ErrorCode.CleanupPending, engine().retryCleanup(peer.contact).code())
        assertEquals(RouteState.CleanupPending, route(peer.route).status)
    }

    @Test fun blockRevokesAfterTheMarkerAndUnblockRestoresNothing() = runBlocking {
        val id = send(peer)
        trust.unavailable = true
        trust.active[PEER] = listOf(peer.relationship)
        engine().setBlocked(peer.contact, true).ok()
        assertTrue(contact(peer).blocked)
        assertEquals(Trust.Revoked, contact(peer).trust)
        assertEquals("Blocked", item(peer, id).lastError)
        engine().runCleanup()
        assertTrue(trust.revoked.isEmpty())
        assertEquals(
            setOf(CleanupKind.Relationship, CleanupKind.PeerRelationships),
            engine().pendingCleanup(peer.contact).map { it.kind }.toSet(),
        )

        chat = fixture.reopen()
        trust.unavailable = false
        now += 30_000
        assertEquals(0, engine().runCleanup())
        assertTrue(peer.relationship in trust.revoked)
        assertEquals(listOf(peer.link), relay.revoked)

        engine().setBlocked(peer.contact, false).ok()
        assertEquals(Trust.Revoked, contact(peer).trust)
        assertNull(chat.transportDao().activeRoute(peer.contact))
        outbound().drain()
        assertTrue(relay.submitted.isEmpty())
        val retry = outbound().retry(peer.conversation, id)
        assertEquals(ErrorCode.VerificationRequired, retry.code())
    }

    @Test fun anUnblockBeforeCleanupSparesALaterRelationshipWithThePeer() = runBlocking {
        trust.unavailable = true
        engine().setBlocked(peer.contact, true).ok()
        engine().setBlocked(peer.contact, false).ok()
        trust.unavailable = false
        trust.active[PEER] = listOf("relationship-after-repair")
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(peer.relationship), trust.revoked)
    }

    @Test fun removeKeepingHistoryPreservesUndeliveredMessagesUntilAbandoned() = runBlocking {
        val id = send(peer)
        engine().remove(peer.contact, deleteHistory = false).ok()
        val row = contact(peer)
        assertNull(row.activeIdentityId)
        assertNotNull(row.retiredAtMs)
        assertEquals(peer.relationship, row.relationshipId)
        assertEquals(PEER, row.identityId)
        assertNotNull(message(peer, id))
        assertNotNull(item(peer, id).payload)
        assertEquals(0, engine().runCleanup())
        assertEquals(listOf(peer.relationship), trust.revoked)
        assertTrue(outbound().abandon(PEER, id))
        assertNull(item(peer, id).payload)
    }

    @Test fun removeDeletingHistoryAbandonsDeliveryAndTombstones() = runBlocking {
        val id = send(peer)
        val kept = send(other)
        engine().remove(peer.contact, deleteHistory = true).ok()
        assertNull(message(peer, id))
        assertEquals(OutboxState.Terminal, item(peer, id).state)
        assertNull(item(peer, id).payload)
        assertNotNull(chat.messageDao().tombstone(PEER, LOCAL, id.toString()))
        assertNotNull(chat.messageDao().dedup(PEER, LOCAL, id.toString()))
        assertNotNull(message(other, kept))
        assertNull(chat.installationDao().conversation(peer.conversation.toString())!!.draft)
    }

    @Test fun deletingHistoryLeavesTrustAndRouteAndDropsDeliveredPayloads() = runBlocking {
        val first = send(peer, "first")
        val second = send(peer, "second")
        outbound().drain()
        // Delivery evidence recorded by the inbound path, which does not finish the outbox item.
        chat.inTransaction {
            chat.messageDao().updateMessage(
                message(peer, first)!!.copy(evidence = us.voidpoint.arqs.chat.runtime.storage.Evidence.PeerAccepted),
            )
        }
        engine().deleteHistory(peer.conversation.toString(), first.toString(), message(peer, first)!!.localOrder).ok()
        assertNull(message(peer, first))
        assertNull(item(peer, first).payload)
        assertNotNull(message(peer, second))
        assertEquals("draft", chat.installationDao().conversation(peer.conversation.toString())!!.draft)
        engine().deleteHistory(peer.conversation.toString(), null).ok()
        assertNull(message(peer, second))
        assertNull(item(peer, second).payload)
        assertEquals(Trust.Verified, contact(peer).trust)
        assertNotNull(chat.transportDao().activeRoute(peer.contact))
        assertEquals(0, engine().runCleanup())
        assertTrue(relay.revoked.isEmpty() && trust.revoked.isEmpty())
    }

    @Test fun serverSwitchRetiresRoutesAndNeverMovesQueuedMessagesByItself() = runBlocking {
        val id = send(peer)
        assertEquals(ErrorCode.Invalid, engine().switchServer("HTTPS://chat.example/").code())
        engine().switchServer("https://new.example").ok()
        assertNull(chat.transportDao().activeServer())
        assertNull(chat.transportDao().activeRoute(peer.contact))
        assertNull(chat.transportDao().activeRoute(other.contact))
        assertEquals(EnrollmentStatus.Unconfigured, chat.installation()!!.enrollmentStatus)
        assertEquals("ref-1", chat.transportDao().server(1)!!.credentialRef)
        assertEquals(Trust.Verified, contact(peer).trust)
        assertEquals(OutboxState.Failed, item(peer, id).state)
        assertTrue(RouteScope.Origin("https://chat.example") in sessions.abandoned)

        val newLink = UUID.randomUUID()
        chat.inTransaction {
            insertServer(2, "https://new.example")
            insertRoute(peer, "route-new", newLink, 2, 2)
        }
        outbound().drain()
        assertTrue(relay.submitted.isEmpty())

        val old = Relay()
        transports = { serverId -> if (serverId == 1) old else relay }
        assertEquals(0, engine().runCleanup())
        assertEquals(setOf(peer.link, other.link), old.revoked.toSet())
        assertTrue(relay.revoked.isEmpty())
        assertNotNull(chat.transportDao().activeRoute(peer.contact))

        outbound().retry(peer.conversation, id).ok()
        assertEquals(1, relay.submitted.size)
    }

    @Test fun aMissingLinkPausesItsRouteWithoutFailingAnythingOrTouchingTrust() = runBlocking {
        val id = send(peer)
        assertTrue(engine().linkMissing(peer.link.toString()))
        assertEquals(RouteState.Unavailable, route(peer.route).status)
        assertNotNull(chat.transportDao().activeRoute(peer.contact))
        assertEquals(Trust.Verified, contact(peer).trust)
        assertTrue(item(peer, id).state != OutboxState.Failed)
        assertEquals(false, engine().linkMissing(peer.link.toString()))
        outbound().drain()
        assertTrue(relay.submitted.isEmpty())
        assertEquals(0, engine().runCleanup())
        assertTrue(relay.revoked.isEmpty())
        assertTrue(engine().linkReturned(peer.link.toString()))
        assertEquals(RouteState.Active, route(peer.route).status)
    }

    @Test fun aReturnedLinkRestoresNoRouteTheUserRetired() = runBlocking<Unit> {
        assertTrue(engine().linkMissing(peer.link.toString()))
        engine().disconnect(peer.contact).ok()
        assertEquals(false, engine().linkReturned(peer.link.toString()))
        assertNull(chat.transportDao().activeRoute(peer.contact))

        assertTrue(engine().linkMissing(other.link.toString()))
        engine().setBlocked(other.contact, true).ok()
        assertEquals(false, engine().linkReturned(other.link.toString()))
        assertNull(chat.transportDao().activeRoute(other.contact))
    }

    @Test fun nicknamesAreUniqueAndLocalOnly() {
        engine().setNickname(peer.contact, "  Pat ").ok()
        assertEquals("Pat", contact(peer).nickname)
        assertEquals(ErrorCode.NicknameConflict, engine().setNickname(other.contact, "PAT").code())
        engine().setNickname(peer.contact, " ").ok()
        assertNull(contact(peer).nickname)
        engine().setMuted(peer.contact, true).ok()
        assertTrue(chat.installationDao().conversation(peer.conversation.toString())!!.muted)
        assertEquals(1, contact(peer).updatedAtMs)
        assertTrue(chat.outboxDao().runnable(now, 10).isEmpty())
    }

    @Test fun ownNameRevisionsAdvanceOnlyOnChangeAndReachEligibleContacts() = runBlocking {
        engine().setOwnName("Me").ok()
        assertEquals(4, chat.installation()!!.displayNameRevision)
        engine().setOwnName(" New ").ok()
        assertEquals(5, chat.installation()!!.displayNameRevision)
        assertEquals(ErrorCode.Invalid, engine().setOwnName("  ").code())
        assertEquals(ErrorCode.Oversize, engine().setOwnName("é".repeat(129)).code())
        engine().setBlocked(other.contact, true).ok()
        assertEquals(1, engine().publishOwnName())
        assertEquals(1, engine().publishOwnName())
        assertEquals(listOf("5"), chat.outboxDao().outboxFor(PEER, "Profile").map { it.dedupeKey })
        assertTrue(chat.outboxDao().outboxFor(OTHER, "Profile").isEmpty())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun picturesStayLocalAndBounded() {
        val directory = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "pictures-${UUID.randomUUID()}")
        val pictures = LocalPictures(chat, directory)
        fun png(side: Int) = ByteArrayOutputStream().also {
            Bitmap.createBitmap(side, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()

        pictures.setContact(peer.contact, AvatarInput(png(4))).ok()
        val first = contact(peer).avatarRef!!
        assertNotNull(pictures.file(first))
        pictures.setOwn(AvatarInput(png(4))).ok()
        pictures.setContact(peer.contact, AvatarInput(png(8))).ok()
        assertNull(pictures.file(first))
        assertEquals(ErrorCode.Unsupported, pictures.setOwn(AvatarInput(byteArrayOf(1, 2, 3))).code())
        assertEquals(ErrorCode.Oversize, pictures.setOwn(AvatarInput(png(4097))).code())
        pictures.setContact(peer.contact, null).ok()
        pictures.setOwn(null).ok()
        assertNull(contact(peer).avatarRef)
        assertEquals(0, directory.listFiles()!!.size)
        assertNull(pictures.file("avatar-/../../x"))
        assertEquals(4, chat.installation()!!.displayNameRevision)
        assertTrue(chat.outboxDao().runnable(now, 10).isEmpty())
    }

    /** What a picture was cut from is kept beside it, only here, and goes with it. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun theWholePictureIsKeptWithTheCutOneAndGoesWithIt() {
        val directory = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "pictures-${UUID.randomUUID()}")
        val pictures = LocalPictures(chat, directory)
        fun png(side: Int) = ByteArrayOutputStream().also {
            Bitmap.createBitmap(side, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val part = PicturePart(.25f, .75f, 1.5f)

        pictures.setOwn(AvatarInput(png(4), png(9), part)).ok()
        pictures.setContact(peer.contact, AvatarInput(png(5), png(10), PicturePart.Middle)).ok()
        assertEquals(6, directory.listFiles()!!.size)
        val own = chat.installation()!!.avatarRef!!
        assertTrue(png(4).contentEquals(pictures.file(own)!!.readBytes()))
        pictures.source(own)!!.let { assertEquals(part, it.part); assertTrue(png(9).contentEquals(it.picture)) }

        // A damaged place, or one set before: the picture itself is what can be adjusted.
        File(directory, "$own.part").writeText("0.5 x 1")
        pictures.source(own)!!.let { assertNull(it.part); assertTrue(png(4).contentEquals(it.picture)) }

        assertEquals(ErrorCode.Unsupported, pictures.setOwn(AvatarInput(png(4), byteArrayOf(1), part)).code())
        assertEquals(6, directory.listFiles()!!.size)
        pictures.setOwn(AvatarInput(png(6))).ok()
        assertNull(pictures.source(own))
        assertEquals(4, directory.listFiles()!!.size)
        pictures.setContact(peer.contact, null).ok()
        pictures.setOwn(null).ok()
        assertEquals(0, directory.listFiles()!!.size)
    }
}
