package us.voidpoint.arqs.chat.core.wire

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult

class FileWireTest {
    private val codec = createChatCodec()
    private val limits = CodecLimits(4096, 4)

    private fun roundTrip(content: ChatContent) {
        val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(1), content)
        val bytes = (codec.encode(event, limits) as CodecResult.Value).value
        assertEquals(event, (codec.decode(bytes, limits) as CodecResult.Value).value)
    }

    @Test
    fun cancelAndFeatureEventsRoundTrip() {
        ChatContent.FileCancel.Reason.entries.forEach { roundTrip(ChatContent.FileCancel(UUID.randomUUID(), it)) }
        roundTrip(ChatContent.Features(listOf("file1")))
        roundTrip(ChatContent.Profile(3, "A", listOf("file1", "tacr1")))
    }

    @Test
    fun malformedProfileFeaturesAreIgnored() {
        val json = """{"v":1,"type":"profile.v1","id":"${UUID.randomUUID()}","created_at":"2026-01-01T00:00:00Z",
            "content":{"revision":1,"display_name":"A","features":"file1"}}""".toByteArray()
        val content = (codec.decode(json, limits) as CodecResult.Value).value.content
        assertEquals(ChatContent.Profile(1, "A"), content)
    }

    @Test
    fun flatObjectsAreStrict() {
        val members = mapOf("a" to "q\"\\\n\u0001é")
        assertEquals(members, parseFlatObject(encodeFlatObject(members)))
        assertNull(parseFlatObject("""{"a":1}""".toByteArray()))
        assertNull(parseFlatObject("""{"a":"1","a":"2"}""".toByteArray()))
        assertNull(parseFlatObject("""{"a":"1"} x""".toByteArray()))
    }
}
