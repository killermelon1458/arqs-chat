package us.voidpoint.arqs.chat.runtime.qualification

import android.content.Context
import android.os.Bundle
import android.os.Process
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.acceptance.CHAT_E2EE_CONFIG
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.PreferenceNotificationMarks
import us.voidpoint.arqs.chat.runtime.platform.PreferenceRetryLedger
import us.voidpoint.arqs.chat.runtime.platform.RuntimeDependencies
import us.voidpoint.arqs.chat.runtime.platform.TransportFactory
import us.voidpoint.arqs.chat.runtime.platform.WorkScheduler
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.e2ee.android.AndroidE2eeClock
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector

/**
 * Shared pieces of the INT device cases. The cases that depend on each other run as separate
 * instrumentation invocations driven by `scripts/int-device.sh`; each one is skipped unless the
 * `intPhase` argument names it, so a plain run of the whole test APK leaves them alone.
 */
internal object IntFixture {
    const val ORIGIN = "https://int.invalid"
    const val CREDENTIAL = "int"

    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun argument(name: String): String? = InstrumentationRegistry.getArguments().getString(name)

    fun requirePhase(name: String) = assumeTrue("driven by scripts/int-device.sh", argument("intPhase") == name)

    /** Appears in `am instrument -r` output as `INSTRUMENTATION_STATUS: int.<key>=<value>`. */
    fun report(key: String, value: Any?) {
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("int.$key", value.toString()) })
    }

    fun reportProcess() = report("pid", Process.myPid())

    private fun stateFile() = File(context.noBackupFilesDir, "int-state.json")

    fun saveState(state: JSONObject) = stateFile().writeText(state.toString())

    fun loadState(): JSONObject {
        check(stateFile().exists()) { "the seed case must run first" }
        return JSONObject(stateFile().readText())
    }

    fun clearState() {
        stateFile().delete()
    }

    fun open(name: String): ChatStore =
        ChatStore(Room.databaseBuilder(context, ChatDatabase::class.java, name).build())

    fun protector() = AndroidKeystoreKeyProtector.create(context)

    fun e2ee(chat: ChatStore) = ChatE2ee(
        ChatE2eeSecurityStore(chat), protector(), config = CHAT_E2EE_CONFIG,
        clock = AndroidE2eeClock.create(context),
    )

    /** Every wrapping key this package holds in the Android Keystore. */
    fun aliases(): Set<String> = KeyStore.getInstance("AndroidKeyStore")
        .apply { load(null) }.aliases().toList().filter { it.startsWith("arqs-e2ee.") }.toSet()

    /** The composed runtime over [chat] with a transport that never touches the network. */
    fun runtime(
        chat: ChatStore,
        transport: TransportPort,
        scheduler: WorkScheduler,
        clock: () -> Long,
    ) = ChatRuntime(
        RuntimeDependencies(
            chat = chat,
            e2ee = e2ee(chat),
            keyProtector = protector(),
            sessionKeyProtector = protector(),
            credentials = { "int-key" },
            notifications = AndroidNotificationSink(context),
            notificationMarks = PreferenceNotificationMarks(context),
            retries = PreferenceRetryLedger(context),
            scheduler = scheduler,
            picturesDirectory = File(context.noBackupFilesDir, "pictures"),
            transports = TransportFactory { transport },
            clock = clock,
        ),
    )
}

/** Records every submission and fails each call as temporary, as an unreachable relay would. */
internal class OfflineTransport : TransportPort {
    val submitted = mutableListOf<CarrierPacket>()

    private fun unavailable() = TransportResult.Failed(TransportFailure.Temporary)

    override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
        submitted += packet
        return unavailable()
    }

    override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = unavailable()
    override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = unavailable()
    override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = unavailable()
    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = unavailable()
    override suspend fun listLinks(): TransportResult<List<RouteLink>> = unavailable()
    override suspend fun revokeLink(id: UUID): TransportResult<Unit> = unavailable()
}

internal class NoScheduler : WorkScheduler {
    override fun ensurePeriodic() = Unit
    override fun scheduleIn(delayMs: Long) = Unit
    override fun cancel() = Unit
}
