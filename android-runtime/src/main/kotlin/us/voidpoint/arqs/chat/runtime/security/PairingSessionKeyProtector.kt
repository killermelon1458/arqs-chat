package us.voidpoint.arqs.chat.runtime.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.e2ee.android.KeystoreKeyException
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val ALIAS_PREFIX = "arqs-chat.pairing-session."
private val ALIAS = Regex("^arqs-chat\\.pairing-session\\.[0-9a-f]{32}$")

/** Row identifier prefix of the current-alias record, which shares the session table. */
internal const val SESSION_KEY_ROW_PREFIX = "key:"
private const val CURRENT = SESSION_KEY_ROW_PREFIX + "current"

private const val VERSION = 0xC1.toByte()
private const val LEGACY_VERSION = 0x01.toByte()
private const val IV_BYTES = 12
private const val TAG_BITS = 128
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private val DOMAIN = "arqs-chat.pairing-session".toByteArray(Charsets.US_ASCII)

/**
 * Where session keys live. It can look up and create a key and nothing else: no session key is ever
 * deleted, including retired ones. Every operation refuses a name outside the session pattern, so
 * an untrusted alias can never reach an identity key.
 */
abstract class SessionKeySource {
    /**
     * Best effort only: an error that surfaces throws, but Android's `containsAlias` may answer
     * false when the keystore daemon fails. So false does not prove absence; loss is acted on only
     * after repeated observations, and a new key always takes a new random alias.
     */
    fun exists(alias: String): Boolean = contains(checked(alias))

    /** Null if the alias is absent or the key is not returned. */
    fun get(alias: String): SecretKey? = if (exists(alias)) load(alias) else null

    /** Never overwrites: refuses an alias that exists or whose existence cannot be checked. */
    fun generate(alias: String) {
        check(!exists(alias)) { "session key alias already exists" }
        create(alias)
    }

    protected abstract fun contains(alias: String): Boolean
    protected abstract fun load(alias: String): SecretKey?
    protected abstract fun create(alias: String)

    private fun checked(alias: String): String {
        require(ALIAS.matches(alias)) { "not a session key alias" }
        return alias
    }
}

/** AES-256-GCM keys in AndroidKeyStore, without user authentication or StrongBox. */
class AndroidSessionKeySource : SessionKeySource() {
    // A fresh handle per call: no monitor of its own, and a failed load is not cached.
    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun contains(alias: String): Boolean = keyStore().containsAlias(alias)

    override fun load(alias: String): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    override fun create(alias: String) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}

/** What a probe of one session key shows. Only [Missing] and [Invalidated] say it cannot be used. */
enum class SessionKeyState {
    Usable,
    Missing,
    Invalidated,
    /** Any other failure. It proves nothing, so the key is never replaced for it (V1 limit). */
    Uncertain,
}

/**
 * [KeyProtector] for pairing-session rows (KEY-R1): one app-owned Keystore key for all rows, named
 * by the `key:current` record. A recorded key is never regenerated; only
 * [forgetCurrent] followed by a save creates another one, under a new random name.
 *
 * Blob: `0xC1 | aliasLen u8 | alias | ivLen u8 (=12) | iv | ciphertext||tag`.
 *
 * The Room write transaction is the only lock. There is deliberately no monitor here, because a
 * save can already run inside an outer transaction.
 *
 * [legacyUnwrap] reads rows written by the library protector (first byte `0x01`). It is read-only:
 * [wrap] always writes the format above. Null drops the fallback.
 */
class PairingSessionKeyProtector(
    private val chatStore: ChatStore,
    private val source: SessionKeySource,
    private val legacyUnwrap: ((ByteArray, ByteArray) -> ByteArray)?,
) : KeyProtector {
    private val random = SecureRandom()

    /** The recorded alias, or null if there is none or the record is not a session alias. */
    fun currentAlias(): String? = chatStore.inTransaction {
        chatStore.pairingSessionDao().session(CURRENT)
            ?.let { String(it.protectedPayload, Charsets.US_ASCII) }
            ?.takeIf { ALIAS.matches(it) }
    }

    /** Drops the record only; the key itself is kept. The next [wrap] makes a new one. */
    fun forgetCurrent() {
        chatStore.inTransaction { chatStore.pairingSessionDao().deleteSession(CURRENT) }
    }

    /** The session alias a blob names in its header, or null for legacy and malformed blobs. */
    fun aliasOf(wrapped: ByteArray): String? {
        if (wrapped.size < 2 || wrapped[0] != VERSION) return null
        val length = wrapped[1].toInt() and 0xff
        if (wrapped.size < 2 + length) return null
        return String(wrapped, 2, length, Charsets.US_ASCII).takeIf { ALIAS.matches(it) }
    }

    fun probe(alias: String): SessionKeyState = try {
        val key = source.get(alias)
        if (key == null) {
            SessionKeyState.Missing
        } else {
            Cipher.getInstance(TRANSFORMATION).init(Cipher.ENCRYPT_MODE, key)
            SessionKeyState.Usable
        }
    } catch (e: Exception) {
        if (invalidated(e)) SessionKeyState.Invalidated else SessionKeyState.Uncertain
    }

    override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray = chatStore.inTransaction {
        val alias = currentAlias() ?: newKey()
        classified {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, source.get(alias) ?: throw notFound())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_BYTES) throw temporary("unexpected IV")
            val name = alias.toByteArray(Charsets.US_ASCII)
            cipher.updateAAD(aad(name, associatedData))
            byteArrayOf(VERSION, name.size.toByte()) + name + byteArrayOf(IV_BYTES.toByte()) + iv +
                cipher.doFinal(plaintext)
        }
    }

    override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray {
        if (legacyUnwrap != null && wrapped.firstOrNull() == LEGACY_VERSION) {
            return legacyUnwrap.invoke(wrapped, associatedData)
        }
        // Any well-formed session alias, so rows under an earlier key read again if it returns.
        val alias = aliasOf(wrapped) ?: throw rejected("unreadable session blob")
        val name = alias.toByteArray(Charsets.US_ASCII)
        val ivAt = 2 + name.size + 1
        if (wrapped.size < ivAt + IV_BYTES + TAG_BITS / 8 || wrapped[ivAt - 1] != IV_BYTES.toByte()) {
            throw rejected("malformed session blob")
        }
        return classified {
            val key = source.get(alias) ?: throw notFound()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrapped, ivAt, IV_BYTES))
            cipher.updateAAD(aad(name, associatedData))
            cipher.doFinal(wrapped, ivAt + IV_BYTES, wrapped.size - ivAt - IV_BYTES)
        }
    }

    /** Generates and records a key in the caller's transaction. */
    private fun newKey(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val alias = ALIAS_PREFIX + bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        try {
            source.generate(alias)
        } catch (e: Exception) {
            throw temporary("cannot generate session key")
        }
        chatStore.pairingSessionDao()
            .saveSession(PairingSessionEntity(CURRENT, alias.toByteArray(Charsets.US_ASCII)))
        return alias
    }

    private fun aad(alias: ByteArray, associatedData: ByteArray): ByteArray {
        val length = java.nio.ByteBuffer.allocate(4).putInt(associatedData.size).array()
        return DOMAIN + byteArrayOf(0, VERSION, alias.size.toByte()) + alias + length + associatedData
    }

    /** Anything ambiguous is temporary. */
    private fun <T> classified(block: () -> T): T = try {
        block()
    } catch (e: KeyUnavailableException) {
        throw e
    } catch (e: AEADBadTagException) {
        throw rejected("session blob failed authentication")
    } catch (e: Exception) {
        throw if (invalidated(e)) rejected("session key invalidated") else temporary("session key unavailable")
    }

    private fun invalidated(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(16).any { it is KeyPermanentlyInvalidatedException }

    private fun temporary(message: String) = KeyUnavailableException(false, message)

    private fun rejected(message: String) = KeyUnavailableException(true, message)

    private fun notFound() = KeyUnavailableException(
        false, "session key not found",
        KeystoreKeyException(
            KeystoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "session key not found", null, true,
        ),
    )
}
