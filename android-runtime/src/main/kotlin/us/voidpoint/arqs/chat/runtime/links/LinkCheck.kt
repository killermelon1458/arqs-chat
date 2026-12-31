package us.voidpoint.arqs.chat.runtime.links

import java.nio.ByteBuffer
import java.util.UUID

/**
 * The two messages with which contacts check a new server link, sealed for their existing trust and
 * sent over that link. Both name the link and its two ends, so that one of them, seen again or seen
 * on another link, proves nothing. The response repeats the random value of the challenge.
 */
class LinkCheck(
    val kind: Kind,
    /** 32 random bytes, as hex. */
    val random: String,
    val linkId: UUID,
    /** The end that entered the code. */
    val challenger: UUID,
    /** The end that made the code. */
    val responder: UUID,
) {
    enum class Kind(val wire: Byte) { Challenge(1), Response(2) }

    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).put(MAGIC).put(kind.wire)
        .put(random.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        .also { for (id in listOf(linkId, challenger, responder)) it.putLong(id.mostSignificantBits).putLong(id.leastSignificantBits) }
        .array()

    companion object {
        private val MAGIC = "arqschat-link1\n".toByteArray(Charsets.US_ASCII)
        const val RANDOM_BYTES = 32
        private val SIZE = MAGIC.size + 1 + RANDOM_BYTES + 3 * 16

        /** Whether [payload] is meant to be one of these, valid or not. */
        fun marks(payload: ByteArray): Boolean =
            payload.size >= MAGIC.size && MAGIC.indices.all { payload[it] == MAGIC[it] }

        fun decode(payload: ByteArray): LinkCheck? {
            if (!marks(payload) || payload.size != SIZE) return null
            val data = ByteBuffer.wrap(payload, MAGIC.size, SIZE - MAGIC.size)
            val wire = data.get()
            val kind = Kind.entries.find { it.wire == wire } ?: return null
            val random = ByteArray(RANDOM_BYTES).also(data::get).joinToString("") { "%02x".format(it) }
            fun id() = UUID(data.getLong(), data.getLong())
            return LinkCheck(kind, random, id(), id(), id())
        }
    }
}
