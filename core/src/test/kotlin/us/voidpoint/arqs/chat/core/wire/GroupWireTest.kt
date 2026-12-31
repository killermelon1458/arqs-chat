package us.voidpoint.arqs.chat.core.wire

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.GroupDescriptor
import us.voidpoint.arqs.chat.core.ports.GroupReply
import us.voidpoint.arqs.chat.core.ports.MemberName

class GroupWireTest {
    private val codec = createChatCodec()
    private val limits = CodecLimits(131_072, 4)
    private val one = "1".repeat(64)
    private val two = "2".repeat(64)
    private val three = "3".repeat(64)
    private val nonce = UUID.fromString("12345678-1234-4567-89ab-123456789abc")
    private val vector = "68de689b81dfe9e2e932f03cff6070bc56ebc5491c750df13f74b88db248f84b"
    private val group = GroupDescriptor.of(one, nonce, listOf(one, two, three))!!
    private val id = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val at = Instant.parse("2026-12-29T10:00:00Z")

    private fun envelope(type: String, content: String) =
        """{"v":1,"type":"$type","id":"$id","created_at":"$at","content":$content}"""

    private val descriptorJson =
        """"group_id":"$vector","creator":"$one","nonce":"$nonce","members":["$one","$two","$three"]"""

    private fun encode(content: ChatContent) = codec.encode(ChatEvent(id, at, content), limits)

    private fun decode(text: String) = codec.decode(text.toByteArray(), limits)

    private fun rejects(text: String, error: CodecError = CodecError.Invalid) =
        assertEquals(text, CodecResult.Rejected(error), decode(text))

    @Test
    fun theReferenceVectorOfTheSpecification() {
        assertEquals(vector, group.groupId)
        assertEquals(vector, GroupDescriptor.create(one, listOf(three, one, two), nonce)!!.groupId)
    }

    /** The expected ID was computed with sha256sum over the serialization written out by hand. */
    @Test
    fun aSecondVectorWithFourMembers() {
        val four = GroupDescriptor.create(
            two, listOf("f".repeat(64), three, one, two), UUID.fromString("9b2d7c3a-0f4e-4a71-8c25-6d1e9f0a2b34"),
        )!!
        assertEquals("b8461551e8de3a3f21a726e7572578eb3a519ed5b5135a1796dbe9cd31673b78", four.groupId)
    }

    @Test
    fun anotherCreatorOrNonceGivesAnotherGroup() {
        val other = GroupDescriptor.create(two, listOf(one, two, three), nonce)!!
        assertNotEquals(vector, other.groupId)
        val again = GroupDescriptor.create(one, listOf(one, two, three))!!
        assertNotEquals(vector, again.groupId)
    }

    @Test
    fun onlyACanonicalRosterIsADescriptor() {
        assertNull(GroupDescriptor.of(one, nonce, listOf(two, one, three)))
        assertNull(GroupDescriptor.of(one, nonce, listOf(one, two)))
        assertNull(GroupDescriptor.of(one, nonce, listOf(one, two, two)))
        assertNull(GroupDescriptor.of("4".repeat(64), nonce, listOf(one, two, three)))
        assertNull(GroupDescriptor.of(one, nonce, listOf(one, two, "A".repeat(64))))
        assertNull(GroupDescriptor.of(one, UUID.fromString("12345678-1234-1567-89ab-123456789abc"), listOf(one, two, three)))
        val many = (0..16).map { "%064x".format(it) }
        assertNull(GroupDescriptor.of(many[0], nonce, many))
        assertEquals(16, GroupDescriptor.of(many[0], nonce, many.take(16))!!.members.size)
    }

    @Test
    fun canonicalBytesOfEveryGroupEvent() {
        val cases = listOf(
            ChatContent.GroupInvite(group, "Trip", listOf(MemberName(three, "Sam \"S\""))) to envelope(
                "group.invite.v1",
                """{$descriptorJson,"name":"Trip","member_names":[{"member":"$three","name":"Sam \"S\""}]}""",
            ),
            ChatContent.GroupInvite(group, null) to envelope("group.invite.v1", "{$descriptorJson}"),
            ChatContent.GroupVote(group, ChatContent.GroupVote.Decision.Accept) to
                envelope("group.vote.v1", """{$descriptorJson,"decision":"accept"}"""),
            ChatContent.GroupVote(group, ChatContent.GroupVote.Decision.Decline) to
                envelope("group.vote.v1", """{$descriptorJson,"decision":"decline"}"""),
            ChatContent.GroupEnd(vector, ChatContent.GroupEnd.Kind.Cancel) to
                envelope("group.end.v1", """{"group_id":"$vector","kind":"cancel"}"""),
            ChatContent.GroupEnd(vector, ChatContent.GroupEnd.Kind.Leave) to
                envelope("group.end.v1", """{"group_id":"$vector","kind":"leave"}"""),
            ChatContent.GroupText(vector, "hi", null) to
                envelope("group.text.v1", """{"group_id":"$vector","text":"hi"}"""),
            ChatContent.GroupText(vector, "hi", GroupReply(two, id)) to envelope(
                "group.text.v1",
                """{"group_id":"$vector","text":"hi","reply_to":{"sender":"$two","message_id":"$id"}}""",
            ),
            ChatContent.GroupReceipt(vector, id, ChatContent.Receipt.Kind.Delivered) to
                envelope("group.receipt.delivered.v1", """{"group_id":"$vector","for_message_id":"$id"}"""),
            ChatContent.GroupReceipt(vector, id, ChatContent.Receipt.Kind.Read) to
                envelope("group.receipt.read.v1", """{"group_id":"$vector","for_message_id":"$id"}"""),
            ChatContent.GroupControlAck(vector, id) to
                envelope("group.control_ack.v1", """{"group_id":"$vector","for_event_id":"$id"}"""),
        )
        for ((content, json) in cases) {
            val bytes = (encode(content) as CodecResult.Value).value
            assertEquals(json, String(bytes))
            assertEquals(ChatEvent(id, at, content), (decode(json) as CodecResult.Value).value)
        }
    }

    @Test
    fun aDescriptorThatDoesNotMatchItsIdIsRejected() {
        val good = """{$descriptorJson,"decision":"accept"}"""
        for (bad in listOf(
            good.replace("\"group_id\":\"68", "\"group_id\":\"69"),
            good.replace("\"creator\":\"$one\"", "\"creator\":\"$two\""),
            good.replace("\"$one\",\"$two\"", "\"$two\",\"$one\""),
            good.replace("12345678-", "22345678-"),
            good.replace("\"$two\",\"$three\"", "\"$two\",\"$two\""),
            good.replace(",\"$three\"]", "]"),
            good.replace("\"accept\"", "\"maybe\""),
            good.replace("\"accept\"", "null"),
            good.replace("\"decision\":\"accept\"", "\"decision\":\"accept\",\"decision\":\"accept\""),
        )) rejects(envelope("group.vote.v1", bad))
    }

    @Test
    fun malformedFieldsAreRejected() {
        val invite = """{$descriptorJson}"""
        fun with(extra: String) = envelope("group.invite.v1", invite.dropLast(1) + "," + extra + "}")
        rejects(with(""""name":null"""))
        rejects(with(""""name":"""""))
        rejects(with(""""name":5"""))
        rejects(with(""""name":"${"é".repeat(65)}""""))
        rejects(with(""""name":"\ud800""""))
        rejects(with(""""member_names":null"""))
        rejects(with(""""member_names":{}"""))
        rejects(with(""""member_names":[{"member":"${"4".repeat(64)}","name":"x"}]"""))
        rejects(with(""""member_names":[{"member":"$two","name":"x"},{"member":"$two","name":"y"}]"""))
        rejects(with(""""member_names":[{"member":"$two"}]"""))
        rejects(with(""""member_names":[{"member":"$two","name":{"a":1}}]"""))
        rejects(envelope("group.text.v1", """{"group_id":"$vector","text":""}"""))
        rejects(envelope("group.text.v1", """{"group_id":"short","text":"x"}"""))
        rejects(envelope("group.text.v1", """{"group_id":"$vector","text":"x","reply_to":null}"""))
        rejects(envelope("group.text.v1", """{"group_id":"$vector","text":"x","reply_to":"$id"}"""))
        rejects(envelope("group.text.v1", """{"group_id":"$vector","text":"x","reply_to":{"sender":"$two"}}"""))
        rejects(envelope("group.end.v1", """{"group_id":"$vector"}"""))
        rejects(envelope("group.control_ack.v1", """{"group_id":"$vector","for_event_id":"nope"}"""))
    }

    @Test
    fun unknownGroupTypesAndOversizeControlAreRefused() {
        rejects(envelope("group.rename.v1", "{}"), CodecError.Unsupported)
        val padded = envelope("group.end.v1", """{"group_id":"$vector","kind":"leave","x":"${"a".repeat(17_000)}"}""")
        rejects(padded, CodecError.Oversize)
        // A text is bounded by the ordinary packet budget, not by the control bound.
        assert(encode(ChatContent.GroupText(vector, "a".repeat(20_000), null)) is CodecResult.Value)
        // The largest invitation still fits.
        val many = (0..15).map { "%064x".format(it) }
        val large = GroupDescriptor.of(many[0], nonce, many)!!
        val names = many.map { MemberName(it, "n".repeat(128)) }
        assert(encode(ChatContent.GroupInvite(large, "g".repeat(128), names)) is CodecResult.Value)
    }
}
