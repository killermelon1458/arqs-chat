package us.voidpoint.arqs.chat.runtime.platform

import android.content.Context
import androidx.room.Room
import java.io.File
import us.voidpoint.arqs.chat.runtime.acceptance.CHAT_E2EE_CONFIG
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.e2ee.android.AndroidE2eeClock
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector

/** Device composition over the app database, the Android Keystore and the system services. */
object AndroidChatRuntime {
    /** Call once per process, off the main thread. */
    fun create(context: Context, credentials: CredentialSource): ChatRuntime {
        val app = context.applicationContext
        val chat = ChatStore(Room.databaseBuilder(app, ChatDatabase::class.java, ChatDatabase.DATABASE_NAME).build())
        val protector = AndroidKeystoreKeyProtector.create(app)
        val e2ee = ChatE2ee(
            ChatE2eeSecurityStore(chat), protector, config = CHAT_E2EE_CONFIG,
            clock = AndroidE2eeClock.create(app),
        )
        return ChatRuntime(
            RuntimeDependencies(
                chat = chat,
                e2ee = e2ee,
                keyProtector = protector,
                credentials = credentials,
                notifications = AndroidNotificationSink(app),
                notificationMarks = PreferenceNotificationMarks(app),
                retries = PreferenceRetryLedger(app),
                scheduler = AndroidWorkScheduler(app),
                picturesDirectory = File(app.noBackupFilesDir, "pictures"),
            ),
        )
    }
}
