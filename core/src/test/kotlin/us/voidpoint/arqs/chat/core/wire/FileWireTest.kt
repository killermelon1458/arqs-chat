package us.voidpoint.arqs.chat.core.wire

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecError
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

    @Test
    fun anOfferSaysWhichChatItIsFor() {
        val transfer = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
        val message = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val group = "2".repeat(64)
        val direct = ChatContent.FileOffer(transfer, "a.jpg", "image/jpeg", 5)
        roundTrip(direct)
        roundTrip(direct.copy(group = ChatContent.GroupFile(group, message)))
        fun decode(type: String, more: String) = codec.decode(
            """{"v":1,"type":"$type","id":"$transfer","created_at":"2026-12-30T10:00:00Z","content":{$more"transfer_id":"$transfer","name":"a.jpg","media_type":"image/jpeg","size":5}}""".toByteArray(),
            limits,
        )
        val named = """"group_id":"$group","message_id":"$message","""
        assertEquals(message, ((decode("group.file.offer.v1", named) as CodecResult.Value).value.content as ChatContent.FileOffer).group!!.messageId)
        // Never read as a file of the direct chat.
        for (more in listOf("", """"group_id":"$group",""", """"message_id":"$message",""", """"group_id":"x","message_id":"$message",""")) {
            assertEquals(CodecResult.Rejected(CodecError.Invalid), decode("group.file.offer.v1", more))
        }
    }
}
