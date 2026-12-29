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
            value?.let(sink::cancel)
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

    /** Takes sender and message out of notifications already shown, without alerting again. */
    @Synchronized
    fun redact() {
        for (id in sink.shown()) {
            val unread = chat.installationDao().conversation(id)?.unreadCount ?: groups.notice(id)?.unread ?: continue
            sink.post(ConversationNotice(id, title = null, text = null, unread = unread, quiet = true))
        }
    }

    /** Call after history of a conversation was deleted, so no deleted preview stays visible. */
    fun cancel(conversationId: String) = sink.cancel(conversationId)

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

    private fun builder() = Notification.Builder(context, CHANNEL)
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
        private const val ID = 1
        private const val GENERIC = "New message"
    }
}
