package us.voidpoint.arqs.chat.runtime.engine

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import us.voidpoint.arqs.chat.runtime.platform.CredentialSource

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val NONCE_BYTES = 12

/**
 * Server API keys, encrypted with one AES-GCM key and bound to their reference. [preferences] must
 * be excluded from backup and device transfer. Values are never logged; calls block.
 */
class CredentialVault(
    private val preferences: SharedPreferences,
    /** The key if it exists. Reading never creates one, which could not open anything stored. */
    private val existing: (() -> SecretKey?)? = null,
    /** The key for storing a new value, created when there is none. */
    private val key: () -> SecretKey,
) : CredentialSource {

    /**
     * True only when the value can never be read again. A failure that may pass, such as the
     * keystore not answering, is not a loss.
     */
    fun lost(credentialRef: String): Boolean = try {
        val stored = preferences.getString(credentialRef, null)
        stored == null || decrypt(credentialRef, stored) == null
    } catch (_: AEADBadTagException) {
        true
    } catch (_: IllegalArgumentException) {
        true
    } catch (_: Exception) {
        false
    }

    /** Null when there is no key. */
    private fun decrypt(credentialRef: String, stored: String): String? {
        val secret = existing?.let { it() ?: return null } ?: key()
        val sealed = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, sealed, 0, NONCE_BYTES))
        cipher.updateAAD(credentialRef.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES), Charsets.UTF_8)
    }

    /** Throws if the value cannot be protected and stored; nothing is kept in clear text. */
    fun put(ref: String, apiKey: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(ref.toByteArray(Charsets.UTF_8))
        val sealed = cipher.iv + cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString(ref, Base64.getEncoder().encodeToString(sealed)).commit()) {
            "credential could not be stored"
        }
    }

    override fun apiKey(credentialRef: String): String? = try {
        preferences.getString(credentialRef, null)?.let { decrypt(credentialRef, it) }
    } catch (_: Exception) {
        null // never surfaced: the cause may carry key material
    }
}

/**
 * The Android Keystore key of [CredentialVault]. Its alias is outside the identity key's namespace,
 * so no identity key cleanup can reach it and nothing here can delete an identity key.
 */
object AndroidCredentialKey {
    const val ALIAS = "us.voidpoint.arqs.chat.credential.v1"
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized
    fun find(): SecretKey? =
        KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    @Synchronized
    fun obtain(): SecretKey {
        find()?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }
}
