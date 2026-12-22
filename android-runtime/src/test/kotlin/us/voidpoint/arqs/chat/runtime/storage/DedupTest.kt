package us.voidpoint.arqs.chat.runtime.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DedupTest : StorageTest() {
    @Test
    fun duplicateDeliveryIsIdempotent() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val first = accept(recipient, message)
        assertTrue(first is MessageInsertion.Inserted)

        val second = accept(recipient, message)
        assertTrue(second is MessageInsertion.Duplicate)

        assertEquals(1, store.messageDao().history(c.conversationId).size)
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
        val stored = store.messageDao().message(recipient, peerIdentity, message.messageId)
        assertNotNull(stored)
        assertEquals((first as MessageInsertion.Inserted).localOrder, stored!!.localOrder)
    }

    @Test
    fun sameIdDifferentContentConflictsAndNeverOverwrites() {
        installation()
        val c = contact()
        val original = incoming(conversationId = c.conversationId, content = "{\"v\":1,\"type\":\"text.v1\",\"id\":\"original\"}")
        val conflicting = incoming(
            messageId = original.messageId,
            conversationId = c.conversationId,
            content = "{\"v\":1,\"type\":\"text.v1\",\"id\":\"original\",\"content\":\"different\"}",
        )

        assertTrue(accept(recipient, original) is MessageInsertion.Inserted)
        val conflict = accept(recipient, conflicting)
        assertTrue(conflict is MessageInsertion.Conflict)

        val stored = store.messageDao().message(recipient, peerIdentity, original.messageId)
        assertNotNull(stored)
        assertEquals(original.content, stored!!.content)
        assertEquals(original.contentDigest, stored.contentDigest)
        assertEquals(1, store.messageDao().history(c.conversationId).size)
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
    }

    @Test
    fun sameIdFromDifferentSendersIsDifferentScope() {
        installation()
        val c = contact()
        val messageId = UUID.randomUUID().toString()
        val first = incoming(messageId = messageId, conversationId = c.conversationId, senderIdentityId = peerIdentity)
        val second = incoming(messageId = messageId, conversationId = c.conversationId, senderIdentityId = otherPeerIdentity)

        assertTrue(accept(recipient, first) is MessageInsertion.Inserted)
        assertTrue(accept(recipient, second) is MessageInsertion.Inserted)

        assertEquals(2, store.messageDao().history(c.conversationId).size)
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
        assertEquals(1, store.messageDao().dedupForSender(recipient, otherPeerIdentity).size)
        assertEquals(
            first.contentDigest,
            store.messageDao().dedup(recipient, peerIdentity, messageId)!!.contentDigest,
        )
        assertEquals(
            second.contentDigest,
            store.messageDao().dedup(recipient, otherPeerIdentity, messageId)!!.contentDigest,
        )
    }

    @Test
    fun dedupKeyIncludesRecipientIdentity() {
        installation()
        val messageId = UUID.randomUUID().toString()
        val contentA = "{\"v\":1,\"type\":\"text.v1\",\"id\":\"$messageId\",\"recipient\":\"a\"}"
        val contentB = "{\"v\":1,\"type\":\"text.v1\",\"id\":\"$messageId\",\"recipient\":\"b\"}"
        store.inTransaction {
            store.messageDao().insertDedup(
                MessageDedupEntity(
                    recipientIdentityId = recipient,
                    senderIdentityId = peerIdentity,
                    messageId = messageId,
                    contentDigest = StorageIds.sha256Hex(contentA),
                    localOrder = 1L,
                    createdAtMs = 1_000L,
                ),
            )
            store.messageDao().insertDedup(
                MessageDedupEntity(
                    recipientIdentityId = otherRecipientIdentity,
                    senderIdentityId = peerIdentity,
                    messageId = messageId,
                    contentDigest = StorageIds.sha256Hex(contentB),
                    localOrder = 2L,
                    createdAtMs = 1_001L,
                ),
            )
        }

        assertEquals(
            StorageIds.sha256Hex(contentA),
            store.messageDao().dedup(recipient, peerIdentity, messageId)!!.contentDigest,
        )
        assertEquals(
            StorageIds.sha256Hex(contentB),
            store.messageDao().dedup(otherRecipientIdentity, peerIdentity, messageId)!!.contentDigest,
        )
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
        assertEquals(1, store.messageDao().dedupForSender(otherRecipientIdentity, peerIdentity).size)
    }

    @Test
    fun racingInsertsWithSameContentProduceOneRow() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)

        val (first, second) = race(
            { accept(recipient, message) },
            { accept(recipient, message) },
        )

        val inserted = listOf(first, second).filterIsInstance<MessageInsertion.Inserted>()
        val duplicates = listOf(first, second).filterIsInstance<MessageInsertion.Duplicate>()
        assertEquals(1, inserted.size)
        assertEquals(1, duplicates.size)
        assertEquals(1, store.messageDao().history(c.conversationId).size)
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
        assertEquals(inserted.single().localOrder, store.messageDao().history(c.conversationId).single().localOrder)
    }

    @Test
    fun racingInsertsWithDifferentContentConflictAndKeepOneOriginal() {
        installation()
        val c = contact()
        val messageId = UUID.randomUUID().toString()
        val first = incoming(messageId = messageId, conversationId = c.conversationId, content = "{\"v\":1,\"id\":\"$messageId\",\"side\":\"first\"}")
        val second = incoming(messageId = messageId, conversationId = c.conversationId, content = "{\"v\":1,\"id\":\"$messageId\",\"side\":\"second\"}")

        val (firstResult, secondResult) = race({ accept(recipient, first) }, { accept(recipient, second) })
        val results = listOf(firstResult, secondResult)
        val inserted = results.filterIsInstance<MessageInsertion.Inserted>()
        val conflicts = results.filterIsInstance<MessageInsertion.Conflict>()
        assertEquals(1, inserted.size)
        assertEquals(1, conflicts.size)
        assertEquals(1, store.messageDao().history(c.conversationId).size)
        val stored = store.messageDao().message(recipient, peerIdentity, messageId)
        assertNotNull(stored)
        assertTrue(stored!!.content == first.content || stored.content == second.content)
        assertEquals(StorageIds.sha256Hex(stored.content), stored.contentDigest)
        assertNotEquals(first.content, second.content)
    }

    @Test
    fun tombstonePreventsResurrectionAndPreservesMarker() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val inserted = accept(recipient, message) as MessageInsertion.Inserted
        assertEquals(1, store.messageDao().history(c.conversationId).size)

        store.inTransaction {
            store.messageDao().insertTombstone(
                MessageTombstoneEntity(
                    recipientIdentityId = recipient,
                    senderIdentityId = peerIdentity,
                    messageId = message.messageId,
                    conversationId = c.conversationId,
                    deletedAtMs = 2_000L,
                    deletionKind = "LocalRemoval",
                    reason = "deleted by user",
                ),
            )
            store.messageDao().deleteMessage(recipient, peerIdentity, message.messageId)
        }
        assertEquals(0, store.messageDao().history(c.conversationId).size)
        assertNotNull(store.messageDao().tombstone(recipient, peerIdentity, message.messageId))
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)

        val reopened = fixture.reopen()
        store = reopened
        val afterReopen = accept(recipient, message)
        assertTrue(afterReopen is MessageInsertion.Tombstoned)
        assertEquals(0, store.messageDao().history(c.conversationId).size)
        assertNotNull(store.messageDao().tombstone(recipient, peerIdentity, message.messageId))
        assertEquals(1, store.messageDao().dedupForSender(recipient, peerIdentity).size)
        assertTrue(inserted.localOrder > 0L)
    }

    @Test
    fun messageAndTombstoneAreScopedToLocalIdentity() {
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        val first = accept(recipient, message) as MessageInsertion.Inserted
        val second = accept(otherRecipientIdentity, message) as MessageInsertion.Inserted
        assertNotEquals(first.localOrder, second.localOrder)
        val dao = store.messageDao()
        assertEquals(first.localOrder, dao.dedup(recipient, peerIdentity, message.messageId)?.localOrder)
        assertEquals(second.localOrder, dao.dedup(otherRecipientIdentity, peerIdentity, message.messageId)?.localOrder)
        store.inTransaction {
            dao.insertTombstone(MessageTombstoneEntity(
                recipient, peerIdentity, message.messageId, c.conversationId, 2_000L, "LocalRemoval", null,
            ))
            dao.deleteMessage(recipient, peerIdentity, message.messageId)
        }
        assertTrue(accept(recipient, message) is MessageInsertion.Tombstoned)
        assertEquals(MessageInsertion.Duplicate, accept(otherRecipientIdentity, message))
        assertEquals(second.localOrder, dao.message(otherRecipientIdentity, peerIdentity, message.messageId)?.localOrder)
    }

    private fun race(
        first: () -> MessageInsertion,
        second: () -> MessageInsertion,
    ): Pair<MessageInsertion, MessageInsertion> {
        val pool: ExecutorService = Executors.newFixedThreadPool(2)
        val barrier = CyclicBarrier(2)
        val firstFuture: Future<MessageInsertion> = pool.submit(
            Callable {
                barrier.await(5, TimeUnit.SECONDS)
                first()
            },
        )
        val secondFuture: Future<MessageInsertion> = pool.submit(
            Callable {
                barrier.await(5, TimeUnit.SECONDS)
                second()
            },
        )
        try {
            return firstFuture.get(10, TimeUnit.SECONDS) to secondFuture.get(10, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            throw AssertionError("racing inserts did not complete", e)
        } finally {
            pool.shutdownNow()
        }
    }
}