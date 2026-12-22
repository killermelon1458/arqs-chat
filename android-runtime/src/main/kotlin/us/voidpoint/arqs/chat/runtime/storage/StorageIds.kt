package us.voidpoint.arqs.chat.runtime.storage

import java.security.MessageDigest
import java.util.UUID

object StorageIds {
    fun newUuid(): String = UUID.randomUUID().toString()

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun identityHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun identityBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "identity hex must have an even length" }
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}