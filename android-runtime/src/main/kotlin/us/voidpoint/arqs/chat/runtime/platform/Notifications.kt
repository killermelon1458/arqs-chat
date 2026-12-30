package us.voidpoint.arqs.chat.runtime.platform

import us.voidpoint.arqs.chat.core.lifecycle.NamedContact
import us.voidpoint.arqs.chat.core.lifecycle.effectiveLabels
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import us.voidpoint.arqs.chat.runtime.groups.MEMBER_LEFT_CONTENT
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ReactionEntity

/** One conversation's notification. [title] and [text] are null when previews are off. */
data class ConversationNotice(
    val conversationId: String,
    val title: String?,
    val text: String?,
    val unread: Int,
    /** Replaces a shown notification without sound or vibration. */
    val quiet: Boolean = false,
) {
    override fun toString(): String = "ConversationNotice(unread=$unread)"
}

interface NotificationSink {
    fun post(notice: ConversationNotice)
    fun cancel(conversationId: String)

    /** Conversations that currently show a notification. */
    fun shown(): Set<String>

    /** A reaction to an own message: silent, beside the notification of messages. */
    fun postReaction(notice: ConversationNotice) = Unit
    fun cancelReaction(conversationId: String) = Unit
    fun shownReactions(): Set<String> = emptySet()
}

/** What a group's notification says now; [title] is null when the group is not to be announced. */
data class GroupNotice(val title: String, val invitation: Boolean, val unread: Int)

/** The groups a notification may be about. */
interface GroupNotices {
    /** Null when [conversationId] is no group of this user that may show a notification now. */
    fun notice(conversationId: String): GroupNotice?

    /** Conversations of invitations not yet announced. */
    fun invitations(): List<String>

    fun announced(conversationId: String)

    /** What to show as the writer of a message. */
    fun sender(conversationId: String, fingerprint: String): String

    object None : GroupNotices {
        override fun notice(conversationId: String): GroupNotice? = null
        override fun invitations(): List<String> = emptyList()
        override fun announced(conversationId: String) = Unit
        override fun sender(conversationId: String, fingerprint: String) = ""
    }
}

/** The highest local message order already considered for a notification. Must survive restarts. */
interface NotificationMarks {
    var lastOrder: Long
}

class PreferenceNotificationMarks(context: Context) : NotificationMarks {
    private val preferences = context.getSharedPreferences("arqs-chat-notifications", Context.MODE_PRIVATE)

    override var lastOrder: Long
        get() = preferences.getLong("lastOrder", 0)
        set(value) {
            preferences.edit().putLong("lastOrder", value).commit()
        }
}

/**
 * Notifications derived from stored messages, so input accepted by any path, including deferred
 * reprocessing or just before a crash, is announced once. Muted, blocked and removed contacts and
 * the conversation on screen are never announced. Calls block.
 */
class MessageNotifications(
    private val chat: ChatStore,
    private val sink: NotificationSink,
    private val marks: NotificationMarks,
    private val groups: GroupNotices = GroupNotices.None,
) {
    /** The conversation the user is looking at, set by the UI. */
    @Volatile var visibleConversationId: String? = null
        set(value) {
            field = value
            value?.let(::cancel)
        }

    @Synchronized
    fun publish() {
        for (id in sink.shown()) {
            if (!eligible(id)) sink.cancel(id)
        }
        val after = marks.lastOrder
        val latest = LinkedHashMap<String, Pair<String, String>>()
        var highest = after
        chat.supportDatabase().query(
            "SELECT localOrder, conversationId, content, senderIdentityId, contentType FROM message " +
                "WHERE direction = 'Incoming' AND localOrder > ? ORDER BY localOrder",
            arrayOf<Any>(after),
        ).use {
            while (it.moveToNext()) {
                highest = it.getLong(0)
                // A line such as "left the group" is not a message.
                if (it.getString(4) != MEMBER_LEFT_CONTENT) latest[it.getString(1)] = it.getString(2) to it.getString(3)
            }
        }
        val previews = chat.installation()?.notificationPreviews == true
        // The same labels as in the app, so that a shared name cannot pass for someone else.
        val labels = effectiveLabels(
            chat.installationDao().activeContacts().map { NamedContact(it.id, it.identityId, it.peerName, it.nickname) },
        )
        for ((conversationId, message) in latest) {
            val (content, sender) = message
            if (conversationId == visibleConversationId || !eligible(conversationId)) continue
            val dao = chat.installationDao()
            val group = groups.notice(conversationId)
            if (group != null) {
                sink.post(
                    ConversationNotice(
                        conversationId,
                        title = if (previews) group.title else null,
                        text = if (previews) "${groups.sender(conversationId, sender)}: $content".take(MAX_PREVIEW_CHARS) else null,
                        unread = group.unread,
                    ),
                )
                continue
            }
            val conversation = dao.conversation(conversationId) ?: continue
            val contact = dao.contact(conversation.contactId) ?: continue
            sink.post(
                ConversationNotice(
                    conversationId,
                    title = if (previews) labels[contact.id] else null,
                    text = if (previews) content.take(MAX_PREVIEW_CHARS) else null,
                    unread = conversation.unreadCount,
                ),
            )
        }
        announceReactions(previews, labels)
        for (conversationId in groups.invitations()) {
            val invitation = groups.notice(conversationId) ?: continue
            if (conversationId != visibleConversationId) {
                sink.post(
                    ConversationNotice(
                        conversationId,
                        title = if (previews) invitation.title else null,
                        text = if (previews) "Group invitation" else null,
                        unread = 1,
                    ),
                )
            }
            groups.announced(conversationId)
        }
        // After posting: an interruption repeats a notification, replacing it, instead of losing it.
        if (highest != after) marks.lastOrder = highest
    }

    /** Neither an unread message nor a reason to move the chat up: only a silent notice, the latest of each chat. */
    private fun announceReactions(previews: Boolean, labels: Map<String, String>) {
        for (id in sink.shownReactions()) if (!hearsReactions(id)) sink.cancelReaction(id)
        val dao = chat.reactionDao()
        val fresh = dao.unannounced()
        for ((conversationId, reaction) in fresh.associateBy { it.conversationId }) {
            if (conversationId == visibleConversationId || !hearsReactions(conversationId)) continue
            val emoji = reaction.emoji
            if (emoji == null) {
                sink.cancelReaction(conversationId)
                continue
            }
            val group = groups.notice(conversationId)
            val contact = chat.installationDao().conversation(conversationId)?.contactId
            val to = messageText(reaction)
            sink.postReaction(
                ConversationNotice(
                    conversationId,
                    title = if (!previews) null else group?.title ?: labels[contact],
                    text = if (!previews) null else {
                        val who = if (group == null) "Reacted" else "${groups.sender(conversationId, reaction.reactor)} reacted"
                        "$who $emoji to: $to".take(MAX_PREVIEW_CHARS)
                    },
                    unread = 0,
                ),
            )
        }
        chat.inTransaction {
            // A newer change of the same person stays to be told.
            for (told in fresh) {
                dao.reaction(told.conversationId, told.author, told.messageId, told.reactor)
                    ?.takeIf { it.seq == told.seq }?.let { dao.save(it.copy(announce = false)) }
            }
        }
    }

    private fun messageText(reaction: ReactionEntity): String = chat.supportDatabase().query(
        "SELECT content FROM message WHERE conversationId = ? AND senderIdentityId = ? AND id = ?",
        arrayOf<Any>(reaction.conversationId, reaction.author, reaction.messageId),
    ).use { if (it.moveToFirst()) it.getString(0) else "" }

    private fun hearsReactions(conversationId: String): Boolean {
        groups.notice(conversationId)?.let { return !it.invitation }
        val conversation = chat.installationDao().conversation(conversationId) ?: return false
        val contact = chat.installationDao().contact(conversation.contactId) ?: return false
        return !conversation.muted && !contact.muted && !contact.blocked && contact.retiredAtMs == null
    }

    /** Takes sender and message out of notifications already shown, without alerting again. */
    @Synchronized
    fun redact() {
        sink.shownReactions().forEach(sink::cancelReaction)
        for (id in sink.shown()) {
            val unread = chat.installationDao().conversation(id)?.unreadCount ?: groups.notice(id)?.unread ?: continue
            sink.post(ConversationNotice(id, title = null, text = null, unread = unread, quiet = true))
        }
    }

    /** Call after history of a conversation was deleted, so no deleted preview stays visible. */
    fun cancel(conversationId: String) {
        sink.cancel(conversationId)
        sink.cancelReaction(conversationId)
    }

    private fun eligible(conversationId: String): Boolean {
        val dao = chat.installationDao()
        groups.notice(conversationId)?.let { return it.invitation || it.unread > 0 }
        val conversation = dao.conversation(conversationId) ?: return false
        val contact = dao.contact(conversation.contactId) ?: return false
        return conversation.unreadCount > 0 && !conversation.muted && !contact.muted &&
            !contact.blocked && contact.retiredAtMs == null
    }

    private companion object {
        const val MAX_PREVIEW_CHARS = 200
    }
}

/**
 * System notifications, marked private with a generic public version. Android shows the public
 * version on a secure lock screen only when the user hides sensitive content there; with that
 * setting off, the lock screen shows name and preview too, unless previews are off in the app.
 * Nothing is posted while notifications are disabled or the permission is not granted.
 */
class AndroidNotificationSink(context: Context) : NotificationSink {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    override fun post(notice: ConversationNotice) {
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val generic = builder().setContentTitle(GENERIC).build()
        val notification = builder()
            .setContentTitle(notice.title ?: GENERIC)
            .setContentText(notice.text)
            .setNumber(notice.unread)
            .setOnlyAlertOnce(notice.quiet)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .setContentIntent(open(notice.conversationId))
            .build()
        manager.notify(notice.conversationId, ID, notification)
    }

    override fun cancel(conversationId: String) = manager.cancel(conversationId, ID)

    override fun shown(): Set<String> = manager.activeNotifications
        .filter { it.id == ID }
        .mapNotNullTo(HashSet()) { it.tag }

    override fun postReaction(notice: ConversationNotice) {
        if (!manager.areNotificationsEnabled()) return
        // Low importance: no sound, vibration or pop-up.
        manager.createNotificationChannel(
            NotificationChannel(REACTIONS, "Reactions", NotificationManager.IMPORTANCE_LOW),
        )
        manager.notify(
            notice.conversationId, REACTION_ID,
            builder(REACTIONS).setContentTitle(notice.title ?: GENERIC_REACTION).setContentText(notice.text)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(builder(REACTIONS).setContentTitle(GENERIC_REACTION).build())
                .setContentIntent(open(notice.conversationId)).build(),
        )
    }

    override fun cancelReaction(conversationId: String) = manager.cancel(conversationId, REACTION_ID)

    override fun shownReactions(): Set<String> = manager.activeNotifications
        .filter { it.id == REACTION_ID }
        .mapNotNullTo(HashSet()) { it.tag }

    private fun builder(channel: String = CHANNEL) = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setAutoCancel(true)

    /**
     * Opens the app at a conversation, through an activity that only this app can start: the
     * launcher activity is open to every app and accepts no conversation. Null if there is none.
     */
    private fun open(conversationId: String): PendingIntent? {
        val intent = Intent(ACTION_OPEN_CONVERSATION).setPackage(context.packageName)
        val target = intent.resolveActivity(context.packageManager) ?: return null
        intent.setComponent(target).putExtra(EXTRA_CONVERSATION_ID, conversationId)
        return PendingIntent.getActivity(
            context, conversationId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL = "messages"
        const val EXTRA_CONVERSATION_ID = "us.voidpoint.arqs.chat.conversation"
        const val ACTION_OPEN_CONVERSATION = "us.voidpoint.arqs.chat.OPEN_CONVERSATION"
        private const val REACTIONS = "reactions"
        private const val ID = 1
        private const val REACTION_ID = 2
        private const val GENERIC = "New message"
        private const val GENERIC_REACTION = "New reaction"
    }
}
