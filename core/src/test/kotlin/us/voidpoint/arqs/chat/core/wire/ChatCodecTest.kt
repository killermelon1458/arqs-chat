package us.voidpoint.arqs.chat.core.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

class ChatCodecTest {
    private val LIMITS = CodecLimits(10_000, 16)
    private val TIGHT = CodecLimits(100, 16)
    private val CODEC: ChatCodec = createChatCodec()

    @Test
    fun checksNumericExtensionsAndKeepsIntegerFieldsStrict() {
        val payload = resourceBytes("text.json").toString(Charsets.UTF_8)
        fun withExtension(number: String) =
            ("{\"extension\":$number," + payload.drop(1)).toByteArray()
        assertTrue(CODEC.decode(withExtension("-1.5e+2"), LIMITS) is CodecResult.Value<*>)
        for (malformed in listOf("01", "1.", "1e+", "١")) {
            assertEquals(CodecResult.Rejected(CodecError.Invalid), CODEC.decode(withExtension(malformed), LIMITS))
        }
        assertEquals(
            CodecResult.Rejected(CodecError.Invalid),
            CODEC.decode(payload.replace("\"v\":1", "\"v\":1.0").toByteArray(), LIMITS),
        )
    }

    @Test
    fun depthCeilingAppliesEvenToLargeCallerLimits() {
        val payload = resourceBytes("text.json").toString(Charsets.UTF_8)
        val nested = "{\"extension\":" + "[".repeat(256) + "0" + "]".repeat(256) + "," + payload.drop(1)
        assertEquals(
            CodecResult.Rejected(CodecError.Invalid),
            CODEC.decode(nested.toByteArray(), CodecLimits(10_000, Int.MAX_VALUE)),
        )
    }

    @Test
    fun charsetConversionDoesNotShareStateBetweenCalls() {
        val expected = resourceBytes("unicode.json")
        val event = decodeOk("unicode.json")
        val workers = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val checks = (1..4).map {
                workers.submit {
                    repeat(100) {
                        val bytes = (CODEC.encode(event, LIMITS) as CodecResult.Value<ByteArray>).value
                        org.junit.Assert.assertArrayEquals(expected, bytes)
                        assertEquals(CodecResult.Value(event), CODEC.decode(bytes, LIMITS))
                    }
                }
            }
            checks.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
    }

    private fun id(digits: String): UUID = UUID.fromString("00000000-0000-0000-0000-00000000$digits")
    private fun instant(text: String): Instant = Instant.parse(text)

    private fun resourceBytes(name: String): ByteArray {
        val stream = this::class.java.getResourceAsStream("/chat-wire/$name")
        assertNotNull("missing resource /chat-wire/$name", stream)
        return stream.readBytes()
    }

    private fun decodeOk(name: String): ChatEvent {
        val result = CODEC.decode(resourceBytes(name), LIMITS)
        assertTrue("expected decoded value for $name, got $result", result is CodecResult.Value)
        return (result as CodecResult.Value<*>).value as ChatEvent
    }

    private fun assertRejected(name: String, error: CodecError) {
        val result = CODEC.decode(resourceBytes(name), LIMITS)
        assertTrue("expected Rejected($error) for $name, got $result", result is CodecResult.Rejected)
        assertSame(error, (result as CodecResult.Rejected).error)
    }

    private fun assertEncodesTo(event: ChatEvent, fixture: String) {
        val encoded = CODEC.encode(event, LIMITS)
        assertTrue("expected encoded value, got $encoded", encoded is CodecResult.Value)
        assertEquals(resourceBytes(fixture).toList(), ((encoded as CodecResult.Value<*>).value as ByteArray).toList())
    }

    private fun assertRoundTrip(fixture: String) {
        val event = decodeOk(fixture)
        assertEncodesTo(event, fixture)
    }

    @Test
    fun textEventDecodesAndEncodesToFoundationFixture() {
        assertRoundTrip("text.json")
    }

    @Test
    fun deliveredReceiptDecodesAndEncodesToFoundationFixture() {
        assertRoundTrip("delivered.json")
    }

    @Test
    fun readReceiptDecodesAndEncodesToFoundationFixture() {
        assertRoundTrip("read.json")
    }

    @Test
    fun profileDecodesAndEncodesToFoundationFixture() {
        assertRoundTrip("profile.json")
    }

    @Test
    fun replyToFixtureDecodesAndEncodes() {
        val event = decodeOk("reply-to.json")
        assertEquals(id("0005"), event.id)
        assertEquals(instant("2026-01-02T03:45:00Z"), event.createdAt)
        val text = assertIs(event.content, ChatContent.Text::class.java)
        assertEquals("réply 🔗 test\nline", text.text)
        assertEquals(id("0001"), text.replyTo)
        assertEncodesTo(event, "reply-to.json")
    }

    @Test
    fun wrongVersionIsUnsupported() {
        assertRejected("wrong-version.json", CodecError.Unsupported)
    }

    @Test
    fun unknownTypeIsUnsupported() {
        val bytes = """{"v":1,"type":"unknown.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Unsupported, (result as CodecResult.Rejected).error)
    }

    @Test
    fun invalidUtf8IsInvalid() {
        assertRejected("invalid-utf-8.json", CodecError.Invalid)
    }

    @Test
    fun duplicateKeysAreInvalid() {
        assertRejected("duplicate-keys.json", CodecError.Invalid)
    }

    @Test
    fun oversizeDecodeIsOversizeBeforeParsing() {
        val result = CODEC.decode(resourceBytes("oversize.json"), TIGHT)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Oversize, (result as CodecResult.Rejected).error)
    }

    @Test
    fun oversizeEncodeIsOversize() {
        val event = ChatEvent(id("0009"), instant("2026-01-01T00:00:00Z"), ChatContent.Text("x".repeat(6000), null))
        val result = CODEC.encode(event, TIGHT)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Oversize, (result as CodecResult.Rejected).error)
    }

    @Test
    fun unicodeRoundTrip() {
        assertRoundTrip("unicode.json")
    }

    @Test
    fun upperBoundaryProfileIsValid() {
        val event = decodeOk("upper-boundary.json")
        val profile = assertIs(event.content, ChatContent.Profile::class.java)
        assertEquals(9223372036854775807L, profile.revision)
        assertEquals(256, utf8ByteCount(profile.displayName))
        assertEncodesTo(event, "upper-boundary.json")
    }

    @Test
    fun emptyTextIsInvalid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{"text":""}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun missingRequiredFieldIsInvalid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z"}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun wrongFieldTypeIsInvalid() {
        val bytes = """{"v":"1","type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{"text":"hi"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun nonCanonicalUuidIsInvalid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-00000000000A","created_at":"2026-01-01T00:00:00Z","content":{"text":"hi"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun trailingDataIsInvalid() {
        val bytes = (resourceBytes("text.json").toString(StandardCharsets.UTF_8) + " junk").toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun negativeRevisionIsInvalid() {
        val bytes = """{"v":1,"type":"profile.v1","id":"00000000-0000-0000-0000-000000000004","created_at":"2026-01-01T00:00:00Z","content":{"revision":-1,"display_name":"x"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun nullOptionalReplyToIsInvalid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{"text":"hi","reply_to":null}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun reorderedSpacedFieldsDecode() {
        val bytes = """ { "v" : 1 , "content" : { "text" : "hello 🌍\nnext" } , "id" : "00000000-0000-0000-0000-000000000001" , "created_at" : "2026-01-01T00:00:00Z" , "type" : "text.v1" } """.toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Value)
        val event = (result as CodecResult.Value<*>).value as ChatEvent
        assertEquals(id("0001"), event.id)
        val text = assertIs(event.content, ChatContent.Text::class.java)
        assertEquals("hello 🌍\nnext", text.text)
        assertNull(text.replyTo)
    }

    @Test
    fun displayNameOver256BytesIsInvalid() {
        val bytes = """{"v":1,"type":"profile.v1","id":"00000000-0000-0000-0000-000000000004","created_at":"2026-01-01T00:00:00Z","content":{"revision":1,"display_name":"${"a".repeat(257)}"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue(result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun decodeRejectsInvalidReplyToUuid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{"text":"hi","reply_to":"not-a-uuid"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue("expected Rejected(Invalid) for malformed reply_to, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun decodeRejectsNonCanonicalReplyToUuid() {
        val bytes = """{"v":1,"type":"text.v1","id":"00000000-0000-0000-0000-000000000001","created_at":"2026-01-01T00:00:00Z","content":{"text":"hi","reply_to":"00000000-0000-0000-0000-00000000000A"}}""".toByteArray(StandardCharsets.UTF_8)
        val result = CODEC.decode(bytes, LIMITS)
        assertTrue("expected Rejected(Invalid) for non-canonical reply_to, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeRejectsEmptyText() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Text("", null))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected Rejected(Invalid) for empty text, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeRejectsNegativeProfileRevision() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Profile(-1, "x"))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected Rejected(Invalid) for negative revision, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeRejectsEmptyProfileDisplayName() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Profile(1, ""))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected Rejected(Invalid) for empty display name, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeRejectsOversizeProfileDisplayName() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Profile(1, "a".repeat(257)))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected Rejected(Invalid) for 257-byte display name, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeRejectsOversizeProfileDisplayNameWithSupplementaryCharacters() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Profile(1, "a".repeat(253) + "🔗"))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected Rejected(Invalid) for 257-byte name with supplementary char, got $result", result is CodecResult.Rejected)
        assertSame(CodecError.Invalid, (result as CodecResult.Rejected).error)
    }

    @Test
    fun encodeAcceptsProfileAt256BytesWithSupplementaryCharacter() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Profile(1, "a".repeat(252) + "🔗"))
        val result = CODEC.encode(event, LIMITS)
        assertTrue("expected value for 256-byte profile with supplementary char, got $result", result is CodecResult.Value)
        val bytes = (result as CodecResult.Value<*>).value as ByteArray
        val decoded = CODEC.decode(bytes, LIMITS)
        assertTrue("encoded profile must round-trip, got $decoded", decoded is CodecResult.Value)
    }

    @Test
    fun encodeIsDeterministic() {
        val event = ChatEvent(id("0001"), instant("2026-01-01T00:00:00Z"), ChatContent.Text("hello 🌍\nnext", null))
        val first = (CODEC.encode(event, LIMITS) as CodecResult.Value<*>).value as ByteArray
        val second = (CODEC.encode(event, LIMITS) as CodecResult.Value<*>).value as ByteArray
        assertEquals(first.toList(), second.toList())
    }

    private fun <T> assertIs(value: Any?, type: Class<T>): T {
        assertTrue("expected $type, got ${value?.javaClass?.name}", type.isInstance(value))
        return type.cast(value)
    }
}
