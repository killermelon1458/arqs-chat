package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * First bytes of every sealed route offer or response. A verified message that starts with them is
 * never an inbound chat message.
 */
internal const val ROUTE_PAYLOAD_PREFIX = "arqschat-route1\n"

internal const val ROUTE_MAX_LIFETIME_SECONDS = 600L
internal const val ROUTE_CLOCK_SKEW_SECONDS = 120L

internal fun isRoutePayload(payload: ByteArray): Boolean {
    val prefix = ROUTE_PAYLOAD_PREFIX.toByteArray(Charsets.UTF_8)
    return payload.size >= prefix.size && payload.copyOf(prefix.size).contentEquals(prefix)
}

/** The authenticated content of a route-only artifact: what E2EE seals to the pinned peer. */
internal sealed interface RoutePayload {
    val exchangeId: UUID
    val origin: String
    val issuedAt: Long
    val expiresAt: Long
    val offerEndpoint: UUID

    data class Offer(
        override val exchangeId: UUID,
        override val origin: String,
        override val issuedAt: Long,
        override val expiresAt: Long,
        override val offerEndpoint: UUID,
        val linkCode: String,
    ) : RoutePayload {
        override fun toString(): String = "RouteOffer(expiresAt=$expiresAt)"
    }

    data class Response(
        override val exchangeId: UUID,
        override val origin: String,
        override val issuedAt: Long,
        override val expiresAt: Long,
        override val offerEndpoint: UUID,
        val offerDigest: String,
        val answerEndpoint: UUID,
        val linkId: UUID,
    ) : RoutePayload

    /** The expiry bounds that hold at import and at approval. */
    fun current(nowSeconds: Long): Boolean = expiresAt > 0 && issuedAt >= 0 &&
        expiresAt - issuedAt in 1..ROUTE_MAX_LIFETIME_SECONDS &&
        issuedAt <= nowSeconds + ROUTE_CLOCK_SKEW_SECONDS && nowSeconds <= expiresAt + ROUTE_CLOCK_SKEW_SECONDS

    fun encode(): ByteArray {
        val json = buildJsonObject {
            put("type", JsonPrimitive(if (this@RoutePayload is Offer) "offer" else "response"))
            put("exchange_id", JsonPrimitive(exchangeId.toString()))
            put("mode", JsonPrimitive("route_only"))
            put("origin", JsonPrimitive(origin))
            put("issued_at", JsonPrimitive(issuedAt))
            put("expires_at", JsonPrimitive(expiresAt))
            put("offer_endpoint", JsonPrimitive(offerEndpoint.toString()))
            when (val payload = this@RoutePayload) {
                is Offer -> put("link_code", JsonPrimitive(payload.linkCode))
                is Response -> {
                    put("offer_digest", JsonPrimitive(payload.offerDigest))
                    put("answer_endpoint", JsonPrimitive(payload.answerEndpoint.toString()))
                    put("link_id", JsonPrimitive(payload.linkId.toString()))
                }
            }
        }
        return (ROUTE_PAYLOAD_PREFIX + json).toByteArray(Charsets.UTF_8)
    }

    companion object {
        private val COMMON = setOf(
            "type", "exchange_id", "mode", "origin", "issued_at", "expires_at", "offer_endpoint",
        )

        fun digest(payload: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

        /** Strict: an exact key set and exact types. Null for anything else. */
        fun decode(payload: ByteArray): RoutePayload? {
            if (!isRoutePayload(payload) || payload.size > PAIRING_WRAPPER_MAX_BYTES) return null
            return try {
                val start = ROUTE_PAYLOAD_PREFIX.length
                val text = Charsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(payload, start, payload.size - start)).toString()
                validateStrictJson(text)
                parse(Json.parseToJsonElement(text) as? JsonObject ?: return null)
            } catch (_: CharacterCodingException) {
                null
            } catch (_: IllegalArgumentException) {
                null // includes the JSON parser's errors
            }
        }

        private fun parse(obj: JsonObject): RoutePayload? {
            fun string(name: String): String? =
                (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun seconds(name: String): Long? = (obj[name] as? JsonPrimitive)?.takeUnless { it.isString }
                ?.content?.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()?.takeIf { it < Int.MAX_VALUE * 4L }
            fun uuid(name: String): UUID? = parseCanonicalUuid(string(name))

            if (string("mode") != "route_only") return null
            val exchangeId = uuid("exchange_id") ?: return null
            val origin = string("origin") ?: return null
            val issuedAt = seconds("issued_at") ?: return null
            val expiresAt = seconds("expires_at") ?: return null
            val offerEndpoint = uuid("offer_endpoint") ?: return null
            return when (string("type")) {
                "offer" -> {
                    if (obj.keys != COMMON + "link_code") return null
                    val code = string("link_code")?.takeIf { it.isNotEmpty() } ?: return null
                    Offer(exchangeId, origin, issuedAt, expiresAt, offerEndpoint, code)
                }
                "response" -> {
                    if (obj.keys != COMMON + setOf("offer_digest", "answer_endpoint", "link_id")) return null
                    val digest = string("offer_digest")?.takeIf { it.length == 64 } ?: return null
                    Response(
                        exchangeId, origin, issuedAt, expiresAt, offerEndpoint, digest,
                        uuid("answer_endpoint") ?: return null, uuid("link_id") ?: return null,
                    )
                }
                else -> null
            }
        }
    }
}

internal fun encodeEnvelope(envelope: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(envelope)

/** Null unless [text] is canonical unpadded Base64URL. */
internal fun decodeEnvelope(text: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(text).takeIf { it.isNotEmpty() && encodeEnvelope(it) == text }
} catch (_: IllegalArgumentException) {
    null
}
