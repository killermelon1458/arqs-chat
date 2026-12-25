package us.voidpoint.arqs.chat.runtime.engine

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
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
    private val key: () -> SecretKey,
) : CredentialSource {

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
        preferences.getString(credentialRef, null)?.let { stored ->
            val sealed = Base64.getDecoder().decode(stored)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, NONCE_BYTES))
            cipher.updateAAD(credentialRef.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES), Charsets.UTF_8)
        }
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
    fun obtain(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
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
