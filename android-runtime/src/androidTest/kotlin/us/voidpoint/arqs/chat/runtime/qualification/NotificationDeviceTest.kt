package us.voidpoint.arqs.chat.runtime.qualification

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.runtime.platform.ConversationNotice
import us.voidpoint.arqs.chat.runtime.platform.MessageNotifications
import us.voidpoint.arqs.chat.runtime.platform.PreferenceNotificationMarks
import us.voidpoint.arqs.chat.runtime.storage.Appearance
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.InstallationEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.Trust

/** Posting through the real NotificationManager. What a lock screen shows is not checked here. */
@RunWith(AndroidJUnit4::class)
class NotificationDeviceTest {
    private val context = IntFixture.context
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val sink = AndroidNotificationSink(context)

    /** Posting and cancelling are asynchronous. */
    private fun await(condition: () -> Boolean): Boolean {
        repeat(50) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun posted(tag: String): StatusBarNotification? = manager.activeNotifications.firstOrNull { it.tag == tag }

    private fun title(notification: Notification) = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun text(notification: Notification) = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** Android 13+ before the script grants POST_NOTIFICATIONS. */
    @Test fun nothingPostedWithoutPermission() {
        IntFixture.requirePhase("nothingPostedWithoutPermission")
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        IntFixture.reportProcess()
        assertFalse(manager.areNotificationsEnabled())
        sink.post(ConversationNotice("int-off", "Name", "Text", 1))
        Thread.sleep(1_000)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun privateNotificationWithGenericPublicVersion() {
        IntFixture.requirePhase("privateNotificationWithGenericPublicVersion")
        IntFixture.reportProcess()
        assertTrue(manager.areNotificationsEnabled())
        try {
            sink.post(ConversationNotice("int-preview", "Int Name", "int preview", 2))
            sink.post(ConversationNotice("int-hidden", null, null, 1))
            assertTrue(await { sink.shown().containsAll(listOf("int-preview", "int-hidden")) })

            val preview = posted("int-preview")!!.notification
            assertEquals("Int Name", title(preview))
            assertEquals("int preview", text(preview))
            assertEquals(Notification.VISIBILITY_PRIVATE, preview.visibility)
            assertEquals("New message", title(preview.publicVersion))
            assertNull(text(preview.publicVersion))

            val hidden = posted("int-hidden")!!.notification
            assertEquals("New message", title(hidden))
            assertNull(text(hidden))

            assertEquals(
                NotificationManager.IMPORTANCE_DEFAULT,
                manager.getNotificationChannel(AndroidNotificationSink.CHANNEL).importance,
            )
            sink.cancel("int-preview")
            assertTrue(await { "int-preview" !in sink.shown() })
        } finally {
            manager.cancelAll()
        }
    }

    @Test fun storedMessageIsAnnouncedOnce() {
        IntFixture.requirePhase("storedMessageIsAnnouncedOnce")
        IntFixture.reportProcess()
        context.deleteDatabase("int-notify.db")
        val chat = IntFixture.open("int-notify.db")
        val conversation = UUID.randomUUID().toString()
        chat.inTransaction {
            chat.installationDao().insertInstallation(
                InstallationEntity(
                    1, IdentityStatus.Available, EnrollmentStatus.Active, null, null, 1, Appearance.System, null,
                    true, true, null, 1,
                ),
            )
            chat.installationDao().insertContact(
                ContactEntity(
                    id = "c", identityId = "peer", activeIdentityId = "peer", relationshipId = "r",
                    conversationId = conversation, peerName = "Int Peer", sharedNameRevision = 0, nickname = null,
                    avatarRef = null, trust = Trust.Verified, blocked = false, muted = false,
                    pairingState = PairingState.Paired, createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
                ),
            )
            chat.installationDao().insertConversation(
                ConversationEntity(conversation, "c", null, null, 1, false, null, 1),
            )
            chat.messageDao().insertMessage(
                MessageEntity(
                    messageId = "m", conversationId = conversation, recipientIdentityId = "me",
                    senderIdentityId = "peer", direction = Direction.Incoming, contentType = "text.v1",
                    content = "int stored text", contentDigest = "d", replyToId = null, senderTimestampMs = 1,
                    evidence = Evidence.PeerAccepted, sendStatus = null, retryable = false, failureReason = null,
                    acceptedAtMs = 1, updatedAtMs = 1,
                ),
            )
        }
        val marks = PreferenceNotificationMarks(context)
        marks.lastOrder = 0
        try {
            MessageNotifications(chat, sink, marks).publish()
            assertTrue(await { conversation in sink.shown() })
            assertEquals("int stored text", text(posted(conversation)!!.notification))

            sink.cancel(conversation)
            assertTrue(await { conversation !in sink.shown() })
            // A new instance, as after a restart, reads the persisted mark.
            MessageNotifications(chat, sink, PreferenceNotificationMarks(context)).publish()
            Thread.sleep(1_000)
            assertFalse(conversation in sink.shown())

            marks.lastOrder = 0
            val notifications = MessageNotifications(chat, sink, marks)
            notifications.publish()
            assertTrue(await { conversation in sink.shown() })
            val row = chat.installationDao().conversation(conversation)!!
            chat.installationDao().updateConversation(row.copy(muted = true))
            notifications.publish()
            assertTrue("muting withdraws it", await { conversation !in sink.shown() })
        } finally {
            manager.cancelAll()
        }
    }
}
