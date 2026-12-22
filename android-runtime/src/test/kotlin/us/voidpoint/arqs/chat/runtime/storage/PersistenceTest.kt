package us.voidpoint.arqs.chat.runtime.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PersistenceTest : StorageTest() {
    @Test
    fun reopenPreservesInstallationContactConversationMessageOutboxReceiptQuarantineAndCleanup() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val inserted = accept(recipient, message) as MessageInsertion.Inserted
        val item = outboxItem(conversationId = c.conversationId, dedupeKey = message.messageId)
        insertOutbox(item)
        insertAttempt(attempt(item.id))
        val intent = receiptIntent(conversationId = c.conversationId, targetMessageId = message.messageId)
        insertReceiptIntent(intent)
        val quarantined = quarantine(contactId = c.id, envelope = ByteArray(16) { (it + 1).toByte() }, deadlineMs = 5_000L)
        insertQuarantine(quarantined)
        val task = cleanupTask(targetId = quarantined.id, targetKind = "quarantine")
        insertCleanupTask(task)
        val configuredServer = server()
        val activeRoute = route(contactId = c.id)

        val reopened = fixture.reopen()
        val reopenedInstallation = reopened.installationDao().installation()
        assertNotNull(reopenedInstallation)
        assertEquals("Fixture", reopenedInstallation!!.displayName)
        assertEquals(1L, reopenedInstallation.displayNameRevision)

        val reopenedContact = reopened.installationDao().contact(c.id)
        assertNotNull(reopenedContact)
        assertEquals(c.conversationId, reopenedContact!!.conversationId)
        assertEquals(peerIdentity, reopenedContact.identityId)

        val reopenedMessage = reopened.messageDao().message(recipient, peerIdentity, message.messageId)
        assertNotNull(reopenedMessage)
        assertEquals(inserted.localOrder, reopenedMessage!!.localOrder)
        assertEquals(message.content, reopenedMessage.content)
        assertEquals(message.contentDigest, reopenedMessage.contentDigest)
        assertEquals(1, reopened.messageDao().dedupForSender(recipient, peerIdentity).size)

        assertNotNull(reopened.outboxDao().outbox(item.id))
        assertEquals(1, reopened.outboxDao().attempts(item.id).size)
        assertNotNull(reopened.outboxDao().receiptIntent(intent.id))
        assertNotNull(reopened.transportDao().quarantine(quarantined.id))
        assertNotNull(reopened.transportDao().cleanupTask(task.id))
        assertNotNull(reopened.transportDao().server(configuredServer.id))
        val reopenedRoute = reopened.transportDao().route(activeRoute.id)
        assertNotNull(reopenedRoute)
        assertEquals(activeRoute.linkId, reopenedRoute!!.linkId)
    }

    @Test
    fun stableLocalIdsAndContentSurviveReopen() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val inserted = accept(recipient, message) as MessageInsertion.Inserted

        val reopened = fixture.reopen()
        val reopenedContact = reopened.installationDao().contact(c.id)
        assertNotNull(reopenedContact)
        assertEquals(c.id, reopenedContact!!.id)
        assertEquals(c.conversationId, reopenedContact.conversationId)
        val reopenedMessage = reopened.messageDao().message(recipient, peerIdentity, message.messageId)
        assertNotNull(reopenedMessage)
        assertEquals(inserted.localOrder, reopenedMessage!!.localOrder)
        assertEquals(message.messageId, reopenedMessage.messageId)
        assertEquals(message.contentDigest, reopenedMessage.contentDigest)
        assertEquals(message.senderTimestampMs, reopenedMessage.senderTimestampMs)
    }

    @Test
    fun monotonicEvidenceNeverRegresses() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val inserted = accept(recipient, message) as MessageInsertion.Inserted

        store.inTransaction {
            store.recordEvidence(inserted.localOrder, Evidence.ServerAccepted, 2_000L)
        }
        store.inTransaction {
            store.recordEvidence(inserted.localOrder, Evidence.Read, 4_000L)
        }
        store.inTransaction {
            store.recordEvidence(inserted.localOrder, Evidence.Queued, 3_000L)
        }

        val stored = store.messageDao().messageByOrder(inserted.localOrder)
        assertNotNull(stored)
        assertEquals(Evidence.Read, stored!!.evidence)
        assertEquals(4_000L, stored.updatedAtMs)
    }

    @Test
    fun lateOutboxResultsPreserveNewerAndTerminalState() {
        val c = contact()
        val item = outboxItem(conversationId = c.conversationId, state = OutboxState.Sending)
        insertOutbox(item)
        insertAttempt(attempt(item.id, attemptNumber = 1))
        insertAttempt(attempt(item.id, attemptNumber = 2))
        store.inTransaction {
            store.recordOutboxAcceptance(item.id, 1, Evidence.ServerAccepted, 2_000L)
        }
        assertEquals(OutboxState.Sending, store.outboxDao().outbox(item.id)?.state)
        store.inTransaction {
            store.recordOutboxAcceptance(item.id, 2, null, 2_100L, "route-revoked", terminal = true)
            store.recordOutboxAcceptance(item.id, 2, Evidence.ServerAccepted, 2_200L)
            store.recordOutboxAcceptance(item.id, 2, Evidence.Queued, 2_050L)
        }
        val stored = store.outboxDao().outbox(item.id)
        assertEquals(OutboxState.Terminal, stored?.state)
        assertEquals("route-revoked", stored?.terminalReason)
        val attempt = store.outboxDao().attempt(item.id, 2)
        assertEquals(true, attempt?.terminal)
        assertEquals(Evidence.ServerAccepted, attempt?.acceptanceEvidence)
    }

    @Test
    fun stableLocalOrderingIgnoresUntrustedSenderTimestamps() {
        installation()
        val c = contact()
        val count = 50
        val messageIds = ArrayList<String>()
        for (index in 0 until count) {
            val messageId = UUID.randomUUID().toString()
            messageIds += messageId
            val message = incoming(
                messageId = messageId,
                conversationId = c.conversationId,
                senderTimestampMs = 100_000L - index.toLong() * 10L,
                acceptedAtMs = 1_000L + index,
                updatedAtMs = 1_000L + index,
            )
            val inserted = accept(recipient, message) as MessageInsertion.Inserted
            assertEquals(index.toLong() + 1L, inserted.localOrder)
        }

        val history = store.messageDao().history(c.conversationId)
        assertEquals(count, history.size)
        assertEquals(messageIds, history.map { it.messageId })
        assertEquals(count.toLong(), history.last().localOrder)
        assertEquals(1L, history.first().localOrder)
        assertEquals((1..count).toList(), history.map { it.localOrder.toInt() })
    }

    @Test
    fun paginationUsesLocalOrderNotSenderTime() {
        installation()
        val c = contact()
        val ids = ArrayList<String>()
        for (index in 0 until 25) {
            val messageId = UUID.randomUUID().toString()
            ids += messageId
            accept(
                recipient,
                incoming(
                    messageId = messageId,
                    conversationId = c.conversationId,
                    senderTimestampMs = 50_000L - index.toLong() * 100L,
                ),
            )
        }

        val firstPage = store.messageDao().pageAfter(c.conversationId, 0L, 10)
        assertEquals((1L..10L).toList(), firstPage.map { it.localOrder })
        assertEquals(ids.take(10), firstPage.map { it.messageId })
        val secondPage = store.messageDao().pageAfter(c.conversationId, firstPage.last().localOrder, 10)
        assertEquals((11L..20L).toList(), secondPage.map { it.localOrder })
        assertEquals(ids.subList(10, 20), secondPage.map { it.messageId })
        val previousPage = store.messageDao().pageBefore(c.conversationId, 20L, 10)
        assertEquals((19L downTo 10L).toList(), previousPage.map { it.localOrder })
        assertEquals(ids.subList(9, 19).reversed(), previousPage.map { it.messageId })
    }

    @Test
    fun rollbackAcrossMultiRowAppWriteIsAtomic() {
        installation()
        val c = contact()
        val first = incoming(conversationId = c.conversationId)
        accept(recipient, first)

        val second = incoming(conversationId = c.conversationId)
        val item = outboxItem(conversationId = c.conversationId, dedupeKey = second.messageId)
        val intent = receiptIntent(conversationId = c.conversationId, targetMessageId = second.messageId)
        val quarantined = quarantine(contactId = c.id)
        val task = cleanupTask(targetId = quarantined.id)

        val thrown = org.junit.Assert.assertThrows(Exception::class.java) {
            store.inTransaction {
                accept(recipient, second)
                insertOutbox(item)
                insertAttempt(attempt(item.id))
                insertReceiptIntent(intent)
                insertQuarantine(quarantined)
                insertCleanupTask(task)
                error("intentional rollback")
            }
        }
        assertNotNull(thrown)

        val history = store.messageDao().history(c.conversationId)
        assertEquals(1, history.size)
        assertEquals(first.messageId, history.single().messageId)
        assertNull(store.messageDao().dedup(recipient, peerIdentity, second.messageId))
        assertTrue(store.outboxDao().outbox(item.id) == null)
        assertTrue(store.outboxDao().attempts(item.id).isEmpty())
        assertNull(store.outboxDao().receiptIntent(intent.id))
        assertNull(store.transportDao().quarantine(quarantined.id))
        assertNull(store.transportDao().cleanupTask(task.id))
    }
}