package us.voidpoint.arqs.chat.core.wire

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.isSingleEmoji
import us.voidpoint.arqs.chat.core.ports.plainEmoji

class ReactionWireTest {
    private val codec = createChatCodec()
    private val limits = CodecLimits(1_024, 4)
    private val id = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val target = UUID.fromString("11111111-2222-4333-8444-555555555555")
    private val at = Instant.parse("2026-12-30T10:00:00Z")
    private val author = "1".repeat(64)
    private val group = "2".repeat(64)

    private fun json(type: String, content: String) =
        """{"v":1,"type":"$type","id":"$id","created_at":"$at","content":{$content}}"""

    private fun rejects(content: String, type: String = "reaction.v1") =
        assertEquals(content, CodecResult.Rejected(CodecError.Invalid), codec.decode(json(type, content).toByteArray(), limits))

    @Test fun theBytesOfEveryForm() {
        for ((content, bytes) in listOf(
            ChatContent.Reaction(target, author, "👍", 3) to
                json("reaction.v1", """"message_id":"$target","author":"$author","seq":3,"emoji":"👍""""),
            ChatContent.Reaction(target, author, null, 4) to
                json("reaction.v1", """"message_id":"$target","author":"$author","seq":4,"emoji":"""""),
            ChatContent.Reaction(target, author, "❤️", 1, group) to
                json("group.reaction.v1", """"group_id":"$group","message_id":"$target","author":"$author","seq":1,"emoji":"❤️""""),
        )) {
            val event = ChatEvent(id, at, content)
            assertEquals(bytes, String((codec.encode(event, limits) as CodecResult.Value).value))
            assertEquals(CodecResult.Value(event), codec.decode(bytes.toByteArray(), limits))
        }
    }

    @Test fun whatIsNoReactionIsRefused() {
        val message = """"message_id":"$target""""
        val by = """"author":"$author""""
        rejects("""$message,$by,"seq":1""")
        rejects("""$message,$by,"seq":1,"emoji":null""")
        rejects("""$message,$by,"seq":1,"emoji":"no"""")
        rejects("""$message,$by,"seq":1,"emoji":"👍👍"""")
        rejects("""$message,$by,"seq":0,"emoji":"👍"""")
        rejects("""$message,$by,"seq":1.5,"emoji":"👍"""")
        rejects("""$message,$by,"seq":99999999999999999999,"emoji":"👍"""")
        rejects("""$message,"author":"me","seq":1,"emoji":"👍"""")
        rejects("""$by,"seq":1,"emoji":"👍"""")
        rejects("""$message,$by,"seq":1,"emoji":"👍"""", type = "group.reaction.v1")
        rejects(""""group_id":"x",$message,$by,"seq":1,"emoji":"👍"""", type = "group.reaction.v1")
        assertEquals(
            CodecResult.Rejected(CodecError.Invalid),
            codec.encode(ChatEvent(id, at, ChatContent.Reaction(target, author, "hi", 1)), limits),
        )
    }

    @Test fun exactlyOneEmoji() {
        for (emoji in listOf(
            "👍", "❤️", "❤", "😂", "👍🏽", "✌🏿", "👨‍👩‍👧‍👦", "👩🏻‍❤️‍💋‍👨🏿", "🏳️‍🌈", "🏴‍☠️", "🇩🇪", "🏴󠁧󠁢󠁳󠁣󠁴󠁿", "1️⃣", "#️⃣", "*⃣",
            "🫠", "🧑‍🧑‍🧒", "🐻‍❄️", "☺️", "©️", "\uD83E\uDEDF",
        )) assertTrue(emoji, isSingleEmoji(emoji))
        for (text in listOf(
            "", " ", "a", "1", "#", "ok", "👍👍", "👍 ", " 👍", "👍a", "🇩", "🇩🇪🇫", "🇩🇪🇫🇷", "👍\u200D", "\u200D👍", "\uFE0F", "👍\uFE0F\uFE0F",
            "👍🏽🏽", "🏴󠁧󠁢", "👍\u200Da", "\uD83D", "👍\u202E", "1️⃣2️⃣", "👍" + "\u200D👍".repeat(20), "👍\u0301", "漢",
        )) assertFalse(text, isSingleEmoji(text))
        assertEquals(plainEmoji("❤️"), plainEmoji("❤"))
    }
}
