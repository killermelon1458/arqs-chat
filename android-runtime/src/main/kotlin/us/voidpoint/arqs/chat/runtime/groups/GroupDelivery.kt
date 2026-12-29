package us.voidpoint.arqs.chat.runtime.groups

import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.runtime.storage.SendStatus

/** What the one history row of an own group message says about all its recipients. */
internal fun ChatStore.saveDelivery(delivery: GroupDeliveryEntity) {
    groupDao().save(delivery)
    summarize(delivery.localIdentity, delivery.messageId)
}

internal fun ChatStore.summarize(local: String, messageId: String) {
    val row = messageDao().message(local, local, messageId) ?: return
    val all = groupDao().deliveries(local, messageId)
    if (all.isEmpty()) return
    // Full evidence only once every intended recipient has it.
    val evidence = all.minOf { it.evidence }
    val open = all.filter { !it.gone && it.evidence < Evidence.PeerAccepted }
    val status = listOf(
        SendStatus.Sending, SendStatus.Queued, SendStatus.Waiting, SendStatus.Failed, SendStatus.ConfirmationUnknown,
    ).firstOrNull { wanted -> open.any { it.sendStatus == wanted } } ?: SendStatus.Settled
    messageDao().updateMessage(
        row.copy(
            evidence = evidence,
            sendStatus = status,
            retryable = open.any { it.retryable },
            failureReason = open.firstOrNull { it.sendStatus == status }?.failureReason,
            updatedAtMs = maxOf(row.updatedAtMs, all.maxOf { it.updatedAtMs }),
        ),
    )
}
