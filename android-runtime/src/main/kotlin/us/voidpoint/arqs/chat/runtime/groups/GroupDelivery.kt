package us.voidpoint.arqs.chat.runtime.groups

import us.voidpoint.arqs.chat.core.outbound.Dispatch
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.Trust

/** A group's messages, files and receipts go only while it is active, between members still in it. */
internal fun ChatStore.groupDispatch(groupId: String, recipient: String): Dispatch {
    val dao = groupDao()
    val group = dao.group(groupId) ?: return Dispatch.End
    if (group.state != GroupState.Active) return Dispatch.End
    val members = dao.members(groupId)
    if (members.none { it.fingerprint == recipient && it.exit == null }) return Dispatch.End
    // While another member's trust is in question nothing of the group is written to anyone.
    val inQuestion = members.filter { it.exit == null && it.fingerprint != group.localIdentity }.any {
        val contact = installationDao().contactByActiveIdentity(it.fingerprint)
        contact == null || contact.blocked || contact.retiredAtMs != null || contact.trust != Trust.Verified
    }
    return if (inQuestion) Dispatch.Hold else Dispatch.Send
}

/** Ways for one member's copy of a file to end that say nothing about the others. */
private val ENDED_BY_CHOICE = listOf("ByUser", "ByPeer", "PacketSize", "ArrivedFirst").map { "TRANSFER_$it" }

/** What the one history row of an own group message says about all its recipients. */
internal fun ChatStore.saveDelivery(delivery: GroupDeliveryEntity) {
    val news = delivery.evidence == Evidence.Read &&
        groupDao().delivery(delivery.member, delivery.messageId)?.evidence != Evidence.Read
    groupDao().save(if (news) delivery.copy(readAtMs = delivery.updatedAtMs) else delivery)
    summarize(delivery.localIdentity, delivery.messageId)
}

internal fun ChatStore.summarize(local: String, messageId: String) {
    val row = messageDao().message(local, local, messageId) ?: return
    val every = groupDao().deliveries(local, messageId)
    if (every.isEmpty()) return
    val all = every.filterNot { it.failureReason in ENDED_BY_CHOICE }.ifEmpty { every }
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
