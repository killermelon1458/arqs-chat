package us.voidpoint.arqs.chat.runtime.qualification.net

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetQCasesTest {
    @Test
    fun payloadAccountingMatchesPinnedServerEnvelope() {
        assertEquals(
            """{"headers":{},"body":"x","data":{},"meta":{}}""".length,
            netQPayloadSizeBytes("x"),
        )
        listOf(NETQ_REFERENCE_PACKET_LIMIT_BYTES, NETQ_REFERENCE_PACKET_LIMIT_BYTES + 1).forEach { target ->
            assertEquals(target, netQPayloadSizeBytes(netQBodyForPayloadBytes(target)))
        }
        assertEquals(262_100, netQBodyForPayloadBytes(262_144).length)
        assertThrows(IllegalArgumentException::class.java) { netQBodyForPayloadBytes(10) }
    }

    @Test
    fun onlyClientErrorsOtherThanTimeoutsAreDefinitive() {
        listOf(400, 401, 403, 404, 409, 413, 422, 429).forEach { assertTrue(netQIsDefinitiveRejection(it)) }
        listOf(200, 302, 408, 425, 499, 500, 502, 503).forEach { assertFalse(netQIsDefinitiveRejection(it)) }
    }

    @Test
    fun rejectionCategoriesAreSanitized() {
        assertEquals("http-400-size", netQRejectionCategory(400, "\"packet exceeds max packet bytes\""))
        assertEquals("http-413-size", netQRejectionCategory(413, "anything"))
        assertEquals(
            "http-409-packet-id-conflict",
            netQRejectionCategory(409, "\"packet_id already used for different packet\""),
        )
        assertEquals("http-409", netQRejectionCategory(409, "\"storage cap reached\""))
        assertEquals("http-400", netQRejectionCategory(400, "private detail"))
        assertTrue(netQIsSizeCategory("http-400-size"))
        assertFalse(netQIsSizeCategory("http-400"))
    }

    @Test
    fun ttlWindowClassifiesReportedExpiry() {
        val start = Instant.parse("2026-12-24T00:00:00Z")
        val end = start.plusSeconds(2)
        fun window(expiresAt: Instant?) = netQTtlWindow(NETQ_SEVEN_DAY_TTL_SECONDS, start, end, expiresAt)
        assertEquals(NetQTtlWindow.ABSENT, window(null))
        assertEquals(NetQTtlWindow.AS_REQUESTED, window(start.plusSeconds(604_801)))
        assertEquals(NetQTtlWindow.SHORTER, window(start.plusSeconds(86_400)))
        assertEquals(NetQTtlWindow.LONGER, window(start.plusSeconds(700_000)))
        assertEquals(
            "ttl_seconds=604800 expires_at_minus_request_start=604801000ms " +
                "request_duration=2000ms window=as_requested",
            netQTtlFinding(NETQ_SEVEN_DAY_TTL_SECONDS, start, end, start.plusSeconds(604_801)),
        )
    }
}
