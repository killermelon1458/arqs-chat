package us.voidpoint.arqs.chat.runtime.qualification.net

import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Pinned server default limit; the deployed limit is an observation, not an assumption. */
const val NETQ_REFERENCE_PACKET_LIMIT_BYTES = 262_144
const val NETQ_SEVEN_DAY_TTL_SECONDS = 604_800L
/** Ten years: large enough to expose a bound, small enough not to overflow server date arithmetic. */
const val NETQ_LARGE_TTL_SECONDS = 315_360_000L
private const val NETQ_TTL_TOLERANCE_MILLIS = 5_000L

/**
 * The pinned server's payload_size_bytes for a body-only packet: compact UTF-8 JSON of headers,
 * body, data and meta. Matches Python's ensure_ascii=False for the ASCII bodies used here.
 */
fun netQPayloadSizeBytes(body: String): Int = buildJsonObject {
    put("headers", buildJsonObject {})
    put("body", JsonPrimitive(body))
    put("data", buildJsonObject {})
    put("meta", buildJsonObject {})
}.toString().toByteArray(Charsets.UTF_8).size

fun netQBodyForPayloadBytes(payloadBytes: Int): String {
    val overhead = netQPayloadSizeBytes("")
    require(payloadBytes > overhead) { "payload size is smaller than the envelope" }
    return "x".repeat(payloadBytes - overhead)
}

/** A 4xx answer means the server did not store the request; timeouts and early data stay uncertain. */
fun netQIsDefinitiveRejection(statusCode: Int): Boolean =
    statusCode in 400..499 && statusCode !in setOf(408, 425, 499)

/** Sanitized: the server detail is only matched, never copied into the result. */
fun netQRejectionCategory(statusCode: Int, detail: String): String = when {
    statusCode == 413 || (statusCode == 400 && "exceeds max packet bytes" in detail) -> "http-$statusCode-size"
    statusCode == 409 && "packet_id already used" in detail -> "http-409-packet-id-conflict"
    else -> "http-$statusCode"
}

fun netQIsSizeCategory(category: String): Boolean = category.endsWith("-size")

enum class NetQTtlWindow { ABSENT, AS_REQUESTED, SHORTER, LONGER }

fun netQTtlWindow(
    requestedSeconds: Long,
    requestStartedAt: Instant,
    responseReceivedAt: Instant,
    expiresAt: Instant?,
): NetQTtlWindow {
    if (expiresAt == null) return NetQTtlWindow.ABSENT
    val offset = Duration.between(requestStartedAt, expiresAt).toMillis()
    val requested = requestedSeconds * 1_000L
    val duration = Duration.between(requestStartedAt, responseReceivedAt).toMillis()
    return when {
        offset < requested - NETQ_TTL_TOLERANCE_MILLIS -> NetQTtlWindow.SHORTER
        offset > requested + duration + NETQ_TTL_TOLERANCE_MILLIS -> NetQTtlWindow.LONGER
        else -> NetQTtlWindow.AS_REQUESTED
    }
}

fun netQTtlFinding(
    requestedSeconds: Long,
    requestStartedAt: Instant,
    responseReceivedAt: Instant,
    expiresAt: Instant?,
): String {
    val offset = expiresAt?.let { "${Duration.between(requestStartedAt, it).toMillis()}ms" } ?: "absent"
    val window = netQTtlWindow(requestedSeconds, requestStartedAt, responseReceivedAt, expiresAt)
    return "ttl_seconds=$requestedSeconds expires_at_minus_request_start=$offset " +
        "request_duration=${Duration.between(requestStartedAt, responseReceivedAt).toMillis()}ms " +
        "window=${window.name.lowercase()}"
}
