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
                fingerprint = "aa".repeat(32),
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
        assertEquals("aa".repeat(32), inv.route!!.fingerprint)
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
        assertThrows(PairingArtifactException::class.java) {
            PairingArtifactCodec().decode("arqschat1:not_valid_base64url!!!!")
        }
    }

    @Test
    fun rejectInvalidUtf8() {
        val invalidUtf8 = byteArrayOf(0x61, 0x62, (0xC0.toByte()), (0xC1.toByte()), 0x63)
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(invalidUtf8)
        assertThrows(PairingArtifactException::class.java) {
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
        val below = empty.copy(e2eeArtifact = atLimit.e2eeArtifact!!.dropLast(1))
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
    fun rejectsNonCanonicalBase64AliasesAndAlphabet() {
        val codec = PairingArtifactCodec()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val json = """{"v":1,"kind":"response","mode":"identity_only","exchange_id":"$exchangeId"}"""
        for (remainder in 1..2) {
            val paddedJson = json + " ".repeat((remainder - json.length % 3 + 3) % 3)
            val canonical = encodeText(paddedJson)
            assertNotNull(codec.decode(canonical))
            val alias = canonical.dropLast(1) + alphabet[alphabet.indexOf(canonical.last()) + 1]
            val error = assertThrows(PairingArtifactException::class.java) { codec.decode(alias) }
            assertTrue(error.message!!.contains("canonical"))
        }
        for (payload in listOf("", "A", "AA=", "AA+", "AA/", "AA\n", "é")) {
            assertThrows(PairingArtifactException::class.java) {
                codec.decode(PAIRING_WRAPPER_PREFIX + payload)
            }
        }
    }

    @Test
    fun rejectsMalformedUtf8Sequences() {
        for (bytes in listOf(
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()),
            byteArrayOf(0x80.toByte()),
        )) {
            val text = PAIRING_WRAPPER_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            val error = assertThrows(PairingArtifactException::class.java) {
                PairingArtifactCodec().decode(text)
            }
            assertTrue(error.message!!.contains("UTF-8"))
        }
    }

    @Test
    fun rejectsMalformedKnownFieldTypes() {
        val codec = PairingArtifactCodec()
        val fields = linkedMapOf(
            "v" to "1", "kind" to "\"response\"", "mode" to "\"identity_only\"",
            "exchange_id" to "\"$exchangeId\"",
        )
        fun decode(overrides: Map<String, String>) {
            val json = (fields + overrides).entries.joinToString(",", "{", "}") { (key, value) ->
                "\"$key\":$value"
            }
            codec.decode(encodeText(json))
        }
        for (name in listOf("kind", "mode", "exchange_id", "reference", "display_name", "e2ee_artifact")) {
            for (value in listOf("null", "true", "1", "{}", "[]")) {
                assertThrows(PairingArtifactException::class.java) { decode(mapOf(name to value)) }
            }
        }
        for (value in listOf("\"1\"", "null", "true", "{}", "[]", "1.0")) {
            assertThrows(PairingArtifactException::class.java) { decode(mapOf("v" to value)) }
        }
        for (value in listOf("null", "true", "1", "\"route\"", "[]")) {
            assertThrows(PairingArtifactException::class.java) { decode(mapOf("route" to value)) }
        }
        for (name in listOf("origin", "endpoint", "fingerprint", "link_code")) {
            for (value in listOf("null", "true", "1", "{}", "[]")) {
                assertThrows(PairingArtifactException::class.java) {
                    decode(mapOf("route" to "{\"$name\":$value}"))
                }
            }
        }
        assertThrows(PairingArtifactException::class.java) {
            decode(mapOf("reference" to "\"not-a-uuid\""))
        }
        decode(emptyMap())
    }

    @Test
    fun rejectsUnpairedSurrogateEscapesAndAcceptsValidPairs() {
        val codec = PairingArtifactCodec()
        for (extension in listOf(
            """{"\uD800":1}""", """{"\uDC00":1}""", """["\uD800"]""",
            """["\uDC00"]""", """["\uD800\u0041"]""", """["\uD800\uD800"]""",
        )) {
            assertThrows(PairingArtifactException::class.java) { codec.decode(withExtension(extension)) }
        }
        val raw = """{"v":1,"kind":"response","mode":"identity_only","exchange_id":"$exchangeId","display_name":"\uD83D\uDE00"}"""
        assertEquals("😀", codec.decode(encodeText(raw)).displayName)
        assertNotNull(codec.decode(withExtension("""{"\uD83D\uDE00":["😀",null,1.5e2]}""")))
    }

    @Test
    fun fullFingerprintRoundTripsInBothArtifactKinds() {
        val codec = PairingArtifactCodec()
        val fingerprint = "0123456789abcdef".repeat(4)
        val route = RouteSection(null, exchangeId, fingerprint, null)
        val invitation = PairingArtifact.Invitation(exchangeId, PairingMode.Combined, null, e2eeArtifact, route)
        val response = PairingArtifact.Response(exchangeId, exchangeId, PairingMode.Combined, null, e2eeArtifact, route)
        for (artifact in listOf(invitation, response)) {
            assertEquals(artifact, codec.decode(codec.encode(artifact)))
        }
        val omitted = invitation.copy(route = route.copy(fingerprint = null))
        assertEquals(omitted, codec.decode(codec.encode(omitted)))
    }

    @Test
    fun rejectsMalformedFingerprintsOnEncodeAndDecode() {
        val codec = PairingArtifactCodec()
        val valid = "ab".repeat(32)
        for (fingerprint in listOf(
            "", "ab".repeat(16), valid.dropLast(1), valid + "a", valid + "ab",
            "g" + valid.drop(1), valid.uppercase(), " " + valid.drop(1),
            valid.dropLast(1) + " ", "０" + valid.drop(1),
            "0x" + valid.drop(2), "ab:".repeat(21) + "a",
        )) {
            val route = RouteSection(null, exchangeId, fingerprint, null)
            val invitation = PairingArtifact.Invitation(exchangeId, PairingMode.Combined, null, e2eeArtifact, route)
            val response = PairingArtifact.Response(exchangeId, exchangeId, PairingMode.Combined, null, e2eeArtifact, route)
            for (artifact in listOf(invitation, response)) {
                assertThrows(PairingArtifactException::class.java) { codec.encode(artifact) }
            }
            for (kind in listOf("invitation", "response")) {
                val raw = """{"v":1,"kind":"$kind","mode":"combined","exchange_id":"$exchangeId","e2ee_artifact":"$e2eeArtifact","route":{"fingerprint":"$fingerprint"}}"""
                assertThrows(PairingArtifactException::class.java) { codec.decode(encodeText(raw)) }
            }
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
            "\"endpoint\":\"{$exchangeId}\",\"fingerprint\":\"0000000000000000000000000000000000000000000000000000000000000000\"}}"
        assertThrows(PairingArtifactException::class.java) { PairingArtifactCodec().decode(encodeText(json)) }
    }

    @Test
    fun acceptsCanonicalLowercaseUuid() {
        val json = "{\"v\":1,\"kind\":\"invitation\",\"mode\":\"combined\",\"exchange_id\":\"$exchangeId\"," +
            "\"e2ee_artifact\":\"$e2eeArtifact\",\"route\":{\"origin\":\"https://example\"," +
            "\"endpoint\":\"$exchangeId\",\"fingerprint\":\"0000000000000000000000000000000000000000000000000000000000000000\"}}"
        assertTrue(PairingArtifactCodec().decode(encodeText(json)) is PairingArtifact.Invitation)
    }
}
