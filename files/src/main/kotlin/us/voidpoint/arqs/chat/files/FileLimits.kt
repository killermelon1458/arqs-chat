package us.voidpoint.arqs.chat.files

import us.voidpoint.arqs.chat.core.inbound.CarrierEnvelope
import us.voidpoint.arqs.chat.core.limits.ServerLimits

/** The ARQS packet limit. A server-reported value can replace the default; nothing probes for it. */
fun interface PacketLimitSource {
    fun packetLimitBytes(): Long

    companion object {
        /** See [ServerLimits]. */
        val DEFAULT_PACKET_LIMIT: Long = ServerLimits().packetBytes
        val Default = PacketLimitSource { DEFAULT_PACKET_LIMIT }
    }
}

/** Which input set a file size limit. */
enum class LimitCause { PacketLimit, Memory, Storage }

data class FileLimit(val bytes: Long, val cause: LimitCause)

/**
 * The one place for file size and storage limits. Every figure is derived from the packet limit and
 * the exact sizes of the ARQS accounting, Base64 and the pinned E2EE envelope; a test seals real
 * payloads at the boundaries so that a library or context change fails the build.
 */
class FileLimits(
    private val packets: PacketLimitSource = PacketLimitSource.Default,
    /** Largest application payload this device will seal or open; also the E2EE library's bound. */
    val memoryPayloadBytes: Long = DEFAULT_MEMORY_PAYLOAD,
) {
    val packetLimit: Long get() = packets.packetLimitBytes()

    /** Envelope bytes of an application payload of [payload] bytes. */
    fun envelopeSize(payload: Long): Long {
        require(payload >= 0)
        val inner = payload + head(payload) + INNER_FIXED
        val signed = inner + head(inner) + SIGNED_FIXED
        val ciphertext = signed + HPKE_TAG
        return ciphertext + head(ciphertext) + OUTER_FIXED
    }

    /** What the server counts for a packet carrying [envelope] bytes. */
    fun accountedSize(envelope: Long): Long = JSON_OVERHEAD + (envelope + 2) / 3 * 4

    /** Largest application payload that fits one packet, ignoring device memory. */
    fun maxPacketPayload(): Long {
        val limit = packetLimit
        var low = 0L
        var high = limit
        while (low < high) {
            val middle = low + (high - low + 1) / 2
            if (accountedSize(envelopeSize(middle)) <= limit) low = middle else high = middle - 1
        }
        return low
    }

    /**
     * The largest file that travels as one packet with [metadataBytes] of metadata. A non-null
     * [availableStorage] is what may still be written without using the reserve.
     */
    fun singlePacket(metadataBytes: Int, availableStorage: Long? = null): FileLimit {
        val packet = maxPacketPayload()
        val payload = minOf(packet, memoryPayloadBytes)
        val bytes = maxOf(0L, payload - FRAME_HEADER_BYTES - metadataBytes)
        val cause = if (packet <= memoryPayloadBytes) LimitCause.PacketLimit else LimitCause.Memory
        return if (availableStorage != null && availableStorage < bytes) {
            FileLimit(maxOf(0L, availableStorage), LimitCause.Storage)
        } else {
            FileLimit(bytes, cause)
        }
    }

    /**
     * Largest envelope accepted from a peer. It follows device memory, not the local packet limit,
     * so a sender whose server allows larger packets is not refused.
     */
    fun maxInboundEnvelopeBytes(): Int = envelopeSize(memoryPayloadBytes).toInt()

    /** Largest inbox batch whose response stays under [responseCapBytes], up to the server's limit. */
    fun maxInboxBatch(
        responseCapBytes: Long = DEFAULT_RESPONSE_CAP,
        serverBatch: Int = ServerLimits().inboxBatch,
    ): Int = (responseCapBytes / (packetLimit + 1024)).coerceIn(1, maxOf(1, serverBatch).toLong()).toInt()

    /** Held custody of one relationship fits at least the in-flight cap of files. */
    fun heldBytesPerRelationship(floor: Long): Long = maxOf(floor, IN_FLIGHT_PER_CONTACT * packetLimit)

    private fun head(length: Long): Long = when {
        length < 24 -> 1
        length < 256 -> 2
        length < 65_536 -> 3
        length <= 0xffff_ffffL -> 5
        else -> 9
    }

    companion object {
        const val DEFAULT_MEMORY_PAYLOAD: Long = 1_048_576
        const val FRAME_HEADER_BYTES = 8

        /**
         * The largest payload whose envelope stays under the 16 MiB the inbox accepts at all. A heap
         * of 512 MiB or more used to size payloads past it, which stopped all sending and receiving.
         */
        const val MAX_MEMORY_PAYLOAD: Long = 16L * 1024 * 1024 - 64 * 1024

        /** The ARQS client's own default, used when the device is not known. */
        const val DEFAULT_RESPONSE_CAP = 64L * 1024 * 1024

        /** What one payload may take, for a heap of [maxHeap] bytes. */
        fun memoryPayload(maxHeap: Long): Long = (maxHeap / 32).coerceIn(DEFAULT_MEMORY_PAYLOAD, MAX_MEMORY_PAYLOAD)

        /** What one inbox response may take: an eighth of the heap, and at least a few packets. */
        fun responseCap(maxHeap: Long): Long = maxOf(4 * memoryPayload(maxHeap), maxHeap / 8)

        /** Unreceipted files per contact that may be in flight. */
        const val IN_FLIGHT_PER_CONTACT = 4

        /** Refusal and cancel replies a minute to one contact. */
        const val REFUSALS_PER_MINUTE = 10

        /** Stored files that arrived without asking. Deleting files frees the quota. */
        const val AUTO_ACCEPT_BYTES_PER_CONTACT: Long = 100L * 1024 * 1024
        const val AUTO_ACCEPT_BYTES_TOTAL: Long = 500L * 1024 * 1024

        private const val MIN_RESERVE: Long = 1024L * 1024 * 1024

        /** Free space never used for files: the larger of 1 GiB and 5 percent of the volume. */
        fun reserve(totalBytes: Long): Long = maxOf(MIN_RESERVE, totalBytes / 20)

        fun availableForFiles(usableBytes: Long, totalBytes: Long): Long =
            maxOf(0L, usableBytes - reserve(totalBytes))

        // Fixed parts of the pinned E2EE encoding with context us.voidpoint.arqs.chat.
        private const val INNER_FIXED = 178L
        private const val SIGNED_FIXED = 73L
        private const val HPKE_TAG = 16L
        private const val OUTER_FIXED = 85L

        /** Compact `{"headers":H,"body":"","data":{},"meta":{}}` with the required headers. */
        val JSON_OVERHEAD: Long = run {
            val headers = CarrierEnvelope.REQUIRED_HEADERS.entries
                .joinToString(",", "{", "}") { "\"${it.key}\":\"${it.value}\"" }
            """{"headers":$headers,"body":"","data":{},"meta":{}}""".toByteArray().size.toLong()
        }
    }
}


