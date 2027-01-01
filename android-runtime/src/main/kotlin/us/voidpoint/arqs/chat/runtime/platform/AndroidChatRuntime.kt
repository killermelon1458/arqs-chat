package us.voidpoint.arqs.chat.runtime.platform

import us.voidpoint.arqs.chat.runtime.groups.ClockAnchorStore
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.core.limits.Limits
import us.voidpoint.arqs.chat.runtime.security.AndroidSessionKeySource
import us.voidpoint.arqs.chat.runtime.security.PairingSessionKeyProtector
import android.content.Context
import androidx.room.Room
import java.io.File
import us.voidpoint.arqs.chat.runtime.acceptance.chatE2eeConfig
import us.voidpoint.arqs.chat.runtime.security.AndroidIdentityLifecycle
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_1_2
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_2_3
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_3_4
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_4_5
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_5_6
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_6_7
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_7_8
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_8_9
import us.voidpoint.arqs.chat.runtime.storage.MIGRATION_9_10
import us.voidpoint.arqs.chat.runtime.files.AndroidStorageSpace
import us.voidpoint.arqs.e2ee.android.AndroidE2eeClock
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector

/** Device composition over the app database, the Android Keystore and the system services. */
object AndroidChatRuntime {
    /** Call once per process. Construction does no database or Keystore work. */
    fun create(context: Context, credentials: CredentialSource): ChatRuntime =
        ChatRuntime(dependencies(context, credentials))

    /** The device dependencies, for a composition that needs them as well as the runtime. */
    fun dependencies(
        context: Context,
        credentials: CredentialSource,
        groups: Boolean = false,
        reactions: Boolean = false,
        groupFiles: Boolean = false,
        transports: TransportFactory = TransportFactory.Arqs,
    ): RuntimeDependencies {
        val app = context.applicationContext
        val chat = ChatStore(Room.databaseBuilder(app, ChatDatabase::class.java, ChatDatabase.DATABASE_NAME)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).build())
        val protector = AndroidKeystoreKeyProtector.create(app)
        val store = ChatE2eeSecurityStore(chat)
        val clock = AndroidE2eeClock.create(app)
        val heap = Runtime.getRuntime().maxMemory()
        val memoryPayload = FileLimits.memoryPayload(heap)
        val limitStore = PreferenceLimitStore(app)
        val limits = Limits(user = limitStore::load, checks = PreferencePacketCheckStore(app))
        val e2ee = ChatE2ee(
            store, protector, config = chatE2eeConfig(memoryPayload.toInt()), clock = clock,
            identities = AndroidIdentityLifecycle(store, protector, clock),
        )
        return RuntimeDependencies(
            chat = chat,
            e2ee = e2ee,
            groups = groups,
            reactions = reactions,
            groupFiles = groupFiles,
            elapsed = android.os.SystemClock::elapsedRealtime,
            bootCount = { android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0) },
            clockAnchor = PreferenceClockAnchorStore(app),
            keyProtector = protector,
            sessionKeyProtector = PairingSessionKeyProtector(chat, AndroidSessionKeySource(), protector::unwrap),
            credentials = credentials,
            notifications = AndroidNotificationSink(app),
            notificationMarks = PreferenceNotificationMarks(app),
            retries = PreferenceRetryLedger(app),
            scheduler = AndroidWorkScheduler(app),
            picturesDirectory = File(app.noBackupFilesDir, "pictures"),
            filesDirectory = File(app.noBackupFilesDir, "files"),
            storageSpace = AndroidStorageSpace(app),
            transports = transports,
            limitStore = limitStore,
            downloads = PreferenceDownloadStore(app),
            metered = { app.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true },
            limits = limits,
            fileLimits = FileLimits({ limits.current().packetBytes }, memoryPayload),
            sendLimits = FileLimits(limits::sendingBytes, memoryPayload),
            responseCapBytes = FileLimits.responseCap(heap),
        )
    }
}

private class PreferenceClockAnchorStore(context: Context) : ClockAnchorStore {
    private val preferences = context.getSharedPreferences("arqs-chat-clock", Context.MODE_PRIVATE)
    override var anchor: String?
        get() = preferences.getString("anchor", null)
        set(value) = preferences.edit().putString("anchor", value).apply()
}
