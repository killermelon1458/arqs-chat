package us.voidpoint.arqs.chat.runtime.storage

/** A finished reply is sent again at most once in this long. */
const val REPLY_REARM_SUPPRESSION_MS: Long = 60_000

/**
 * One reply intent per (peer it goes to, kind, message). A finished intent is re-armed at most once
 * per suppression window; pending, sending and terminal intents are left alone. Call inside a
 * transaction.
 */
fun ChatStore.armReply(kind: ReceiptKind, peer: String, messageId: String, conversationId: String, nowMs: Long) {
    val intent = recordReceiptIntentIfAbsent(newId(), peer, kind, messageId, conversationId, nowMs)
    val finished = intent.state == ReceiptState.Sent || intent.state == ReceiptState.Failed
    if (finished && nowMs - intent.updatedAtMs >= REPLY_REARM_SUPPRESSION_MS) {
        outboxDao().updateReceiptIntent(
            intent.copy(
                state = ReceiptState.Pending, attemptCount = 0, nextAttemptAtMs = null, lastError = null,
                updatedAtMs = nowMs,
            ),
        )
    }
}
