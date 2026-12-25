package us.voidpoint.arqs.chat.files

import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import us.voidpoint.arqs.chat.core.ports.isFileFrame
import us.voidpoint.arqs.chat.core.wire.encodeFlatObject
import us.voidpoint.arqs.chat.core.wire.parseFlatObject

/** A file that travels in one packet. [name] and [mediaType] are already sanitized. */
class SingleFile(
    val transferId: UUID,
    val name: String,
    val mediaType: String,
    val createdAt: Instant,
    val content: ByteArray,
) {
    val sha256: String get() = sha256Hex(content)

    override fun toString(): String = "SingleFile(size=${content.size})"
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class AvatarFrame(val revision: Long, val content: ByteArray) {
    override fun toString(): String = "AvatarFrame(revision=$revision, size=${content.size})"
}

/**
 * Binary application payload: magic, frame version, kind, then for a single file a two byte
 * metadata length, metadata JSON and the file bytes. Parsing is strict.
 */
object FileFrame {
    private const val VERSION: Byte = 1
    private const val KIND_SINGLE: Byte = 1
    private const val KIND_AVATAR: Byte = 2
    private const val KIND_TRANSFER: Byte = 3
    private const val PURPOSE = "file"
    private const val PURPOSE_AVATAR = "avatar"
    private val KEYS = setOf("transfer_id", "name", "media_type", "size", "sha256", "created_at", "purpose")
    private val KEYS_AVATAR = setOf("revision", "size", "sha256", "purpose")

    fun encode(file: SingleFile): ByteArray {
        val metadata = metadata(
            file.transferId, file.name, file.mediaType, file.content.size.toLong(), file.sha256,
            file.createdAt.toString(),
        )
        require(metadata.size <= 0xffff)
        val out = ByteArray(FileLimits.FRAME_HEADER_BYTES + metadata.size + file.content.size)
        byteArrayOf(0, 'A'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), VERSION, KIND_SINGLE).copyInto(out)
        out[6] = (metadata.size ushr 8).toByte()
        out[7] = metadata.size.toByte()
        metadata.copyInto(out, FileLimits.FRAME_HEADER_BYTES)
        file.content.copyInto(out, FileLimits.FRAME_HEADER_BYTES + metadata.size)
        return out
    }

    /** One TACR frame of a chunked transfer behind the file frame header. */
    fun encodeTransfer(frame: ByteArray): ByteArray =
        byteArrayOf(0, 'A'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), VERSION, KIND_TRANSFER) + frame

    fun decodeTransfer(payload: ByteArray): ByteArray? {
        if (!isFileFrame(payload) || payload.size <= TRANSFER_HEADER || payload[4] != VERSION || payload[5] != KIND_TRANSFER) return null
        return payload.copyOfRange(TRANSFER_HEADER, payload.size)
    }

    private const val TRANSFER_HEADER = 6

    /** The most metadata this name and type can need, for a limit known before the file is read. */
    fun maxMetadataBytes(name: String, mediaType: String): Int = metadata(
        UUID(0, 0), name, mediaType, Long.MAX_VALUE, "0".repeat(64), "+1000000000-12-31T23:59:59.999999999Z",
    ).size

    /** Null for an unknown version or kind, wrong lengths, or metadata that does not describe the bytes. */
    fun decode(payload: ByteArray): SingleFile? {
        if (!isFileFrame(payload) || payload.size < FileLimits.FRAME_HEADER_BYTES) return null
        if (payload[4] != VERSION || payload[5] != KIND_SINGLE) return null
        val length = (payload[6].toInt() and 0xff shl 8) or (payload[7].toInt() and 0xff)
        val start = FileLimits.FRAME_HEADER_BYTES + length
        if (start > payload.size) return null
        val fields = parseFlatObject(payload.copyOfRange(FileLimits.FRAME_HEADER_BYTES, start)) ?: return null
        if (fields.keys != KEYS || fields["purpose"] != PURPOSE) return null
        val id = fields.getValue("transfer_id").let { text ->
            try {
                UUID.fromString(text).takeIf { it.toString() == text }
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: return null
        val created = try {
            Instant.parse(fields.getValue("created_at"))
        } catch (_: DateTimeParseException) {
            return null
        }
        val content = payload.copyOfRange(start, payload.size)
        if (fields["size"] != content.size.toString() || fields["sha256"] != sha256Hex(content)) return null
        return SingleFile(
            id, FileNames.sanitize(fields.getValue("name")), FileNames.mediaType(fields.getValue("media_type")),
            created, content,
        )
    }

    fun encodeAvatar(frame: AvatarFrame): ByteArray {
        require(frame.revision >= 1)
        val metadata = avatarMetadata(frame.revision, frame.content.size.toLong(), sha256Hex(frame.content))
        require(metadata.size <= 0xffff)
        val out = ByteArray(FileLimits.FRAME_HEADER_BYTES + metadata.size + frame.content.size)
        byteArrayOf(0, 'A'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), VERSION, KIND_AVATAR).copyInto(out)
        out[6] = (metadata.size ushr 8).toByte()
        out[7] = metadata.size.toByte()
        metadata.copyInto(out, FileLimits.FRAME_HEADER_BYTES)
        frame.content.copyInto(out, FileLimits.FRAME_HEADER_BYTES + metadata.size)
        return out
    }

    fun decodeAvatar(payload: ByteArray): AvatarFrame? {
        if (!isFileFrame(payload) || payload.size < FileLimits.FRAME_HEADER_BYTES) return null
        if (payload[4] != VERSION || payload[5] != KIND_AVATAR) return null
        val length = (payload[6].toInt() and 0xff shl 8) or (payload[7].toInt() and 0xff)
        val start = FileLimits.FRAME_HEADER_BYTES + length
        if (start > payload.size) return null
        val fields = parseFlatObject(payload.copyOfRange(FileLimits.FRAME_HEADER_BYTES, start)) ?: return null
        if (fields.keys != KEYS_AVATAR || fields["purpose"] != PURPOSE_AVATAR) return null
        val revision = fields.getValue("revision").let { text ->
            text.toLongOrNull()?.takeIf { it >= 1 && it.toString() == text }
        } ?: return null
        val content = payload.copyOfRange(start, payload.size)
        if (fields["size"] != content.size.toString() || fields["sha256"] != sha256Hex(content)) return null
        return AvatarFrame(revision, content)
    }

    fun maxAvatarMetadataBytes(): Int = avatarMetadata(Long.MAX_VALUE, Long.MAX_VALUE, "0".repeat(64)).size

    private fun metadata(id: UUID, name: String, type: String, size: Long, sha256: String, created: String) =
        encodeFlatObject(
            linkedMapOf(
                "transfer_id" to id.toString(), "name" to name, "media_type" to type, "size" to size.toString(),
                "sha256" to sha256, "created_at" to created, "purpose" to PURPOSE,
            ),
        )

    private fun avatarMetadata(revision: Long, size: Long, sha256: String) =
        encodeFlatObject(
            linkedMapOf(
                "revision" to revision.toString(), "size" to size.toString(), "sha256" to sha256,
                "purpose" to PURPOSE_AVATAR,
            ),
        )
}
