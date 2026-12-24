package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.PairingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.UUID

class PairingArtifactTest {

    private val exchangeId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val e2eeArtifact = "e2ee1:invitation:deadbeef"

    private fun encodeText(json: String): String {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return "arqschat1:$base64"
    }

    private fun invitationText(): String {
        val artifact = PairingArtifact.Invitation(
            exchangeId = exchangeId,
            mode = PairingMode.Combined,
            displayName = "Alice",
            e2eeArtifact = e2eeArtifact,
            route = RouteSection(
                origin = "https://chat.example",
                endpoint = UUID.randomUUID(),
                fingerprint = "aa".repeat(16),
                linkCode = "link-code",
            ),
        )
        return PairingArtifactCodec().encode(artifact)
    }

    @Test
    fun encodeDecodeInvitationRoundTrip() {
        val text = invitationText()
        val decoded = PairingArtifactCodec().decode(text)
        assertTrue(decoded is PairingArtifact.Invitation)
        val inv = decoded as PairingArtifact.Invitation
        assertEquals(exchangeId, inv.exchangeId)
        assertEquals(PairingMode.Combined, inv.mode)
        assertEquals("Alice", inv.displayName)
        assertEquals(e2eeArtifact, inv.e2eeArtifact)
        assertNotNull(inv.route)
        assertEquals("https://chat.example", inv.route!!.origin)
        assertEquals("aa".repeat(16), inv.route!!.fingerprint)
        assertEquals("link-code", inv.route!!.linkCode)
    }

    @Test
    fun encodeDecodeResponseRoundTrip() {
        val reference = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val artifact = PairingArtifact.Response(
            exchangeId = exchangeId,
            reference = reference,
            mode = PairingMode.IdentityOnly,
            displayName = null,
            e2eeArtifact = e2eeArtifact,
            route = null,
        )
        val text = PairingArtifactCodec().encode(artifact)
        val decoded = PairingArtifactCodec().decode(text)
        assertTrue(decoded is PairingArtifact.Response)
        val resp = decoded as PairingArtifact.Response
        assertEquals(reference, resp.reference)
        assertEquals(PairingMode.IdentityOnly, resp.mode)
        assertNull(resp.route)
    }

    @Test
    fun rejectWrongPrefix() {
        assertThrows(PairingArtifactException::class.java) {
            PairingArtifactCodec().decode("other:whatever")
        }
    }

    @Test
    fun rejectUnsupportedVersion() {
        val text = encodeText("{\"v\":2,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\",\"e2ee_artifact\":\"$e2eeArtifact\"}")
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(text) }
    }

    @Test
    fun rejectMissingKind() {
        val text = encodeText("{\"v\":1,\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\",\"e2ee_artifact\":\"$e2eeArtifact\"}")
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(text) }
    }

    @Test
    fun rejectInvalidMode() {
        val text = encodeText("{\"v\":1,\"kind\":\"invitation\",\"mode\":\"bogus\",\"exchange_id\":\"$exchangeId\",\"e2ee_artifact\":\"$e2eeArtifact\"}")
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(text) }
    }

    @Test
    fun rejectMissingExchangeId() {
        val text = encodeText("{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"e2ee_artifact\":\"$e2eeArtifact\"}")
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(text) }
    }

    @Test
    fun rejectMissingE2eeArtifactForInvitation() {
        val text = encodeText("{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"}")
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(text) }
    }

    @Test
    fun rejectByteCapExceeded() {
        val huge = "e2ee1:" + "x".repeat(20_000)
        val artifact = PairingArtifact.Invitation(
            exchangeId = exchangeId, mode = PairingMode.Combined, displayName = null,
            e2eeArtifact = huge, route = null,
        )
        assertThrows(IllegalArgumentException::class.java) { PairingArtifactCodec().encode(artifact) }
    }

    @Test
    fun rejectNonCanonicalPadding() {
        val text = invitationText()
        // Force padding onto the canonical (unpadded) base64url.
        val padded = text + "=="
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(padded) }
    }

    @Test
    fun rejectInvalidBase64() {
        assertThrows(IllegalArgumentException::class.java) {
            PairingArtifactCodec().decode("arqschat1:not_valid_base64url!!!!")
        }
    }

    @Test
    fun rejectInvalidUtf8() {
        val invalidUtf8 = byteArrayOf(0x61, 0x62, (0xC0.toByte()), (0xC1.toByte()), 0x63)
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(invalidUtf8)
        assertThrows(IllegalArgumentException::class.java) {
            PairingArtifactCodec().decode("arqschat1:$base64")
        }
    }

    @Test
    fun rejectDuplicateWrapperKey() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"mode\":\"identity_only\",\"exchange_id\":\"$exchangeId\",\"e2ee_artifact\":\"$e2eeArtifact\"}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun rejectDuplicateNestedRouteKey() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"route\":{\"origin\":\"https://one.example\"," +
            "\"origin\":\"https://two.example\"}}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun ignoresWrapperKeysInsideStringValues() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"display_name\":\"escaped \\\"mode\\\":\\\"value\\\"\",\"e2ee_artifact\":\"$e2eeArtifact\"}"
        assertTrue(PairingArtifactCodec().decode(encodeText(json)) is PairingArtifact.Invitation)
    }

    @Test
    fun encodeProducesCanonicalUnpaddedBase64url() {
        val text = invitationText()
        val base64 = text.substring("arqschat1:".length)
        assertFalse(base64.contains('='))
        assertFalse(base64.contains('+'))
        assertFalse(base64.contains('/'))
        // Round-trips through the strict decoder.
        assertNotNull(PairingArtifactCodec().decode(text))
    }

    @Test
    fun encodedTextBoundaryRoundTripsAndRejectsNextByte() {
        val codec = PairingArtifactCodec()
        val empty = PairingArtifact.Invitation(
            exchangeId = exchangeId, mode = PairingMode.Combined, displayName = null,
            e2eeArtifact = "", route = null,
        )
        val emptyText = codec.encode(empty)
        val emptyJsonBytes = Base64.getUrlDecoder()
            .decode(emptyText.substring(PAIRING_WRAPPER_PREFIX.length)).size
        // The prefix counts toward the 16 KiB text cap; unpadded Base64 expands 3 bytes to 4.
        val maxJsonBytes = (PAIRING_WRAPPER_MAX_BYTES - PAIRING_WRAPPER_PREFIX.length) * 3 / 4
        val atLimit = empty.copy(e2eeArtifact = "x".repeat(maxJsonBytes - emptyJsonBytes))
        val text = codec.encode(atLimit)
        assertEquals(PAIRING_WRAPPER_MAX_BYTES, text.toByteArray(Charsets.UTF_8).size)
        assertEquals(atLimit, codec.decode(text))
        val below = empty.copy(e2eeArtifact = atLimit.e2eeArtifact.dropLast(1))
        assertTrue(codec.encode(below).length < PAIRING_WRAPPER_MAX_BYTES)
        assertEquals(below, codec.decode(codec.encode(below)))
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(atLimit.copy(e2eeArtifact = atLimit.e2eeArtifact + "x"))
        }
        val error = assertThrows(PairingArtifactException::class.java) { codec.decode(text + "A") }
        assertTrue(error.message!!.contains("text exceeds"))
    }

    @Test
    fun oversizedMalformedTextRejectedBeforeBase64Processing() {
        val codec = PairingArtifactCodec()
        val oversized = PAIRING_WRAPPER_PREFIX + "!".repeat(PAIRING_WRAPPER_MAX_BYTES)
        val error = assertThrows(PairingArtifactException::class.java) { codec.decode(oversized) }
        assertTrue(error.message!!.contains("text exceeds"))
    }

    @Test
    fun encodedSizeCountsUtf8BytesNotOnlyCharacters() {
        val text = PAIRING_WRAPPER_PREFIX + "é".repeat(PAIRING_WRAPPER_MAX_BYTES / 2)
        assertTrue(text.length < PAIRING_WRAPPER_MAX_BYTES)
        assertTrue(text.toByteArray(Charsets.UTF_8).size > PAIRING_WRAPPER_MAX_BYTES)
        val error = assertThrows(PairingArtifactException::class.java) {
            PairingArtifactCodec().decode(text)
        }
        assertTrue(error.message!!.contains("text exceeds"))
    }

    @Test
    fun rejectJsonOver16KiBInboundBound() {
        val padding = "x".repeat(20_000)
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"padding\":\"$padding\"}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun rejectExcessiveNestingDepth() {
        var json = "{\"v\":1}"
        repeat(70) { json = "{\"k\":" + json + "}" }
        val full = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"deep\":$json}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(full)) }
    }

    private fun withExtension(extension: String): String =
        encodeText("""{"v":1,"kind":"invitation","mode":"combined","exchange_id":"$exchangeId","e2ee_artifact":"$e2eeArtifact","extra":$extension}""")

    @Test
    fun structuralDepthBoundary() {
        val codec = PairingArtifactCodec()
        fun nested(depth: Int) = "[".repeat(depth) + "0" + "]".repeat(depth)
        assertNotNull(codec.decode(withExtension(nested(PAIRING_WRAPPER_MAX_DEPTH - 1))))
        val error = assertThrows(PairingArtifactException::class.java) {
            codec.decode(withExtension(nested(PAIRING_WRAPPER_MAX_DEPTH)))
        }
        assertTrue(error.message!!.contains("nesting depth"))
    }

    @Test
    fun structuralWorkBoundary() {
        val codec = PairingArtifactCodec()
        // Root object, five required scalar values, and the extension array count as seven.
        fun array(count: Int) = List(count) { "0" }.joinToString(",", "[", "]")
        assertNotNull(codec.decode(withExtension(array(PAIRING_WRAPPER_MAX_WORK - 7))))
        val error = assertThrows(PairingArtifactException::class.java) {
            codec.decode(withExtension(array(PAIRING_WRAPPER_MAX_WORK - 6)))
        }
        assertTrue(error.message!!.contains("work bound"))
    }

    @Test
    fun rejectsEscapedEquivalentKeysAtAnyDepth() {
        val codec = PairingArtifactCodec()
        for (extension in listOf(
            """{"a":1,"\u0061":2}""",
            """[{"a/b":1,"a\/b":2}]""",
            """{"😀":1,"\uD83D\uDE00":2}""",
        )) {
            val error = assertThrows(PairingArtifactException::class.java) {
                codec.decode(withExtension(extension))
            }
            assertTrue(error.message!!.contains("Duplicate JSON object key"))
        }
    }

    @Test
    fun acceptsValidNestedExtensionsAndIndependentKeyScopes() {
        val extension = """{"a":[{"a":-1.25e+2},{"\u0061":true},null,false,{},[]],"b":"escaped \"quote\""}"""
        assertNotNull(PairingArtifactCodec().decode(withExtension(extension)))
    }

    @Test
    fun rejectsMalformedStructuresBeforeTreeParsing() {
        val codec = PairingArtifactCodec()
        for (extension in listOf(
            """{"a" 1}""", """{"a":1,}""", "[1,]", "[1 2]", "[",
            """{"a":"\q"}""", """{"a":"\u00xz"}""", "01", "1.", "1e+", "tru",
            "true false", """{"a":}""",
        )) {
            val error = assertThrows(PairingArtifactException::class.java) {
                codec.decode(withExtension(extension))
            }
            assertTrue(error.message!!.contains("Malformed pairing artifact JSON"))
        }
    }

    @Test
    fun rejectUppercaseExchangeId() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA\",\"e2ee_artifact\":\"$e2eeArtifact\"}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun rejectBracedExchangeId() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"{$exchangeId}\",\"e2ee_artifact\":\"$e2eeArtifact\"}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun rejectNonCanonicalRouteEndpoint() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"route\":{\"origin\":\"https://example\"," +
            "\"endpoint\":\"{$exchangeId}\",\"fingerprint\":\"00000000000000000000000000000000\"}}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun acceptsCanonicalLowercaseUuid() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"route\":{\"origin\":\"https://example\"," +
            "\"endpoint\":\"$exchangeId\",\"fingerprint\":\"00000000000000000000000000000000\"}}"
        assertTrue(PairingArtifactCodec().decode(encodeText(json)) is PairingArtifact.Invitation)
    }
}
