package us.voidpoint.arqs.chat.runtime.pairing

import java.util.UUID
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import kotlinx.coroutines.runBlocking
import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.security.PairingSessionKeyProtector
import us.voidpoint.arqs.chat.runtime.security.SessionKeySource
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.android.KeystoreKeyException
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val TEST_ORIGIN = "https://chat.example"

/** AES-GCM protector that authenticates associated data and can inject wrap/unwrap failures. */
internal class GcmTestProtector : KeyProtector {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")

    /** When set, the matching operation throws with this `permanent` value. */
    var wrapFailure: Boolean? = null
    var unwrapFailure: Boolean? = null

    /** Associated data whose key is "not found", signalled as the Android protector does. */
    val missingKeys = mutableSetOf<String>()

    /** Lets this many further wraps succeed before [wrapFailure] applies. */
    var wrapsBeforeFailure = 0

    override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        wrapFailure?.let {
            if (wrapsBeforeFailure > 0) wrapsBeforeFailure-- else throw KeyUnavailableException(it, "injected wrap")
        }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, associatedData).doFinal(plaintext)
    }

    override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray {
        unwrapFailure?.let { throw KeyUnavailableException(it, "injected unwrap") }
        if (String(associatedData) in missingKeys) {
            throw KeyUnavailableException(
                false, "wrapping key not found",
                KeystoreKeyException(
                    KeystoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "wrapping key not found", null, true,
                ),
            )
        }
        return try {
            cipher(Cipher.DECRYPT_MODE, wrapped.copyOf(12), associatedData).doFinal(wrapped, 12, wrapped.size - 12)
        } catch (e: AEADBadTagException) {
            throw KeyUnavailableException(true, "authentication failed", e)
        }
    }

    private fun cipher(mode: Int, nonce: ByteArray, associatedData: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(associatedData)
        }
}

/** Software session keys behind the real [SessionKeySource] checks, with injectable failures. */
internal class InMemorySessionKeys : SessionKeySource() {
    val keys = java.util.concurrent.ConcurrentHashMap<String, SecretKey>()

    /** Every alias that reached the store of keys. */
    val asked: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    var generated = 0
    var existsFailure: (() -> Exception)? = null
    var loadFailure: (() -> Exception)? = null
    var createFailure: (() -> Exception)? = null
    val invalidated = mutableSetOf<String>()

    override fun contains(alias: String): Boolean {
        asked += alias
        existsFailure?.let { throw it() }
        return keys.containsKey(alias)
    }

    override fun load(alias: String): SecretKey? {
        loadFailure?.let { throw it() }
        if (alias in invalidated) throw android.security.keystore.KeyPermanentlyInvalidatedException()
        return keys[alias]
    }

    override fun create(alias: String) {
        createFailure?.let { throw it() }
        check(!keys.containsKey(alias)) { "overwrite" }
        generated++
        keys[alias] = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    }
}

/** One installation: its own database, pinned E2EE engine, protector and coordinator. */
internal class TestParty(
    var origin: String = TEST_ORIGIN,
    relay: FakeRelay? = null,
    private val routeOnly: Boolean = false,
    /** Protects session rows with the KEY-R1 protector over these keys, instead of [protector]. */
    val sessionKeys: InMemorySessionKeys? = null,
    private val e2eeClock: E2eeClock = E2eeClock.system(),
) : AutoCloseable {
    val transport = relay?.Client()
    private val routes get() = transport?.let { PairingRouteCoordinator(it, it.endpoint, origin) }
    val fixture = StorageTestFixture()
    var chatStore: ChatStore = fixture.open()
    val protector = GcmTestProtector()
    val clock = FakePairingClock(System.currentTimeMillis())
    var e2ee = newE2ee()
    val identity = e2ee.initializeIdentity()
    var coordinator = newCoordinator()

    init {
        // A party with a relay has enrolled, as the application records before it offers any route.
        if (transport != null) useAccount()
    }

    private fun newE2ee() = ChatE2ee(
        store = ChatE2eeSecurityStore(chatStore), protector = protector,
        context = ApplicationContext.of(APPLICATION_CONTEXT), config = E2eeConfig.defaults(),
        clock = e2eeClock,
    )

    fun sessionProtector(): KeyProtector =
        sessionKeys?.let { PairingSessionKeyProtector(chatStore, it, protector::unwrap) } ?: protector

    fun newCoordinator() =
        PairingCoordinator(chatStore, e2ee, sessionProtector(), clock, origin, routes, routeOnly)

    /** Process restart: reopened database, new engine and coordinator over the same durable state. */
    fun restart() {
        chatStore = fixture.reopen()
        e2ee = newE2ee()
        coordinator = newCoordinator()
    }

    fun start(mode: PairingMode): PairingSession = coordinator.startPairing(mode, null).ok()

    /** Start and, when this party is enrolled, issue the link offer. */
    fun startRouted(mode: PairingMode = PairingMode.Combined): PairingSession =
        start(mode).let { runBlocking { coordinator.prepareRouteOffer(it.id) }.ok() }

    fun routeResult(session: PairingSession): PairingResult =
        runBlocking { coordinator.retryPairingRoute(session.id) }

    fun session(session: PairingSession): PairingSession = coordinator.session(session.id)!!

    fun export(session: PairingSession): PairingBytes =
        (coordinator.exportPairing(session.id) as Admission.Accepted<PairingBytes>).value

    fun import(bytes: PairingBytes, source: PairingSource = PairingSource.Paste): PairingSession =
        coordinator.importPairing(bytes, source).ok()

    fun approveResult(session: PairingSession, peer: TestParty, replace: String? = null): PairingResult =
        coordinator.approvePairing(
            session.id, session.review!!,
            replace?.let { us.voidpoint.arqs.chat.contract.ContactId(java.util.UUID.fromString(it)) },
        )

    fun approve(session: PairingSession, peer: TestParty): PairingSession = approveResult(session, peer).ok()

    /** Records the server account the application enrolled, replacing any earlier one. */
    fun useAccount(origin: String = this.origin, client: UUID = requireNotNull(transport).endpoint) {
        retireAccount()
        val endpoint = client.toString()
        chatStore.transportDao().insertServer(
            ServerEntity(
                origin = origin, enrollmentMode = ServerEnrollmentMode.Public, enrollmentState = ServerState.Active,
                credentialRef = "server-" + java.util.UUID.randomUUID(), nodeEndpoint = endpoint,
                defaultEndpoint = endpoint, activeKey = "active", createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
            ),
        )
    }

    fun retireAccount() {
        val dao = chatStore.transportDao()
        dao.activeServer()?.let {
            dao.updateServer(it.copy(activeKey = null, enrollmentState = ServerState.Retired, retiredAtMs = 1))
        }
    }

    override fun close() = fixture.close()
}

internal fun PairingResult.ok(): PairingSession = when (this) {
    is PairingResult.Ok -> session
    is PairingResult.Rejected -> throw AssertionError("rejected: $error")
}

internal fun PairingResult.rejected() = (this as PairingResult.Rejected).error

internal fun pairingText(bytes: PairingBytes): String = String(bytes.copyBytes(), Charsets.UTF_8)
internal fun pairingBytes(text: String) = PairingBytes(text.toByteArray(Charsets.UTF_8))

