package us.voidpoint.arqs.chat.core.outbound

import java.util.Base64
import java.util.UUID
import us.voidpoint.arqs.chat.core.ports.CarrierPacket

/** Line-based form of the carrier request, persisted so a retry repeats it exactly. */
internal object PacketRequest {
    val HEADERS = linkedMapOf(
        "arqs_envelope" to "v1",
        "arqs_type" to "encrypted.v1",
        "content_type" to "application/octet-stream",
        "content_transfer_encoding" to "base64",
        "content_encoding" to "identity",
        "encryption" to "hpke-ed25519.v1",
    )

    fun encode(from: UUID, to: UUID, ttlSeconds: Int): String =
        (listOf("1", ttlSeconds.toString(), from.toString(), to.toString()) +
            HEADERS.map { "${it.key}=${it.value}" }).joinToString("\n")

    fun packet(packet: OutboundPacket): CarrierPacket {
        val lines = packet.request.split("\n")
        return CarrierPacket(
            id = packet.packetId,
            version = lines[0].toInt(),
            ttlSeconds = lines[1].toInt(),
            from = UUID.fromString(lines[2]),
            to = UUID.fromString(lines[3]),
            headers = lines.drop(4).associate { it.substringBefore('=') to it.substringAfter('=') },
            base64Body = Base64.getEncoder().encodeToString(packet.envelope),
        )
    }
}

/** A packet for a sealed [envelope] that is not kept in the outbox. */
fun sealedPacket(from: UUID, to: UUID, ttlSeconds: Int, envelope: ByteArray): CarrierPacket = CarrierPacket(
    id = UUID.randomUUID(), version = 1, ttlSeconds = ttlSeconds, from = from, to = to,
    headers = PacketRequest.HEADERS, base64Body = Base64.getEncoder().encodeToString(envelope),
)
