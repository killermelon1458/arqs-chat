package us.voidpoint.arqs.chat.core.ports

import java.time.Instant
import java.util.UUID

data class RouteLink(val id: UUID, val from: UUID, val to: UUID, val bidirectional: Boolean)
data class LinkOffer(val code: String, val expiresAtEpochSeconds: Long?) {
    override fun toString(): String = "LinkOffer(expiresAtEpochSeconds=$expiresAtEpochSeconds)"
}

data class CarrierPacket(
    val id: UUID,
    val from: UUID,
    val to: UUID,
    val version: Int,
    val base64Body: String,
    val headers: Map<String, String>,
    val ttlSeconds: Int?,
) {
    override fun toString(): String = "CarrierPacket(id=$id, version=$version)"
}

data class Delivery(val id: UUID, val packet: CarrierPacket)
enum class Submission { Accepted, Duplicate }

/** [expiresAt] is the server-reported packet expiry, when the server supplied one. */
data class SubmissionReceipt(val result: Submission, val expiresAt: Instant?)
enum class TransportFailure { Invalid, Oversize, Unauthorized, NotFound, Conflict, RateLimited, Temporary, Uncertain }

sealed interface TransportResult<out T> {
    data class Ok<T>(val value: T) : TransportResult<T>
    data class Failed(
        val kind: TransportFailure,
        val retryAfterSeconds: Long? = null,
        /** No byte of the request left the device, so the attempt cannot have had an effect. */
        val neverSent: Boolean = false,
    ) : TransportResult<Nothing>
}

/** One client for an enrolled node, with authenticated origin bound at construction. */
interface TransportPort {
    /** Drops every open connection, so that the next request makes a new one. */
    fun reconnect() {}

    suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt>
    suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>>
    suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit>
    suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer>
    suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink>
    suspend fun listLinks(): TransportResult<List<RouteLink>>
    suspend fun revokeLink(id: UUID): TransportResult<Unit>
}
