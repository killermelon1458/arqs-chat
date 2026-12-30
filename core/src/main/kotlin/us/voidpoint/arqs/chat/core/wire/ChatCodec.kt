package us.voidpoint.arqs.chat.core.wire

import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.GROUP_CONTROL_MAX_BYTES
import us.voidpoint.arqs.chat.core.ports.GROUP_MAX_MEMBERS
import us.voidpoint.arqs.chat.core.ports.GROUP_NAME_MAX_BYTES
import us.voidpoint.arqs.chat.core.ports.GroupDescriptor
import us.voidpoint.arqs.chat.core.ports.GroupReply
import us.voidpoint.arqs.chat.core.ports.MemberName
import us.voidpoint.arqs.chat.core.ports.isFingerprint
import us.voidpoint.arqs.chat.core.ports.isSingleEmoji
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

const val WIRE_VERSION = 1
private val UTF8 = StandardCharsets.UTF_8

private val JSON_WHITESPACE = setOf(' ', '\t', '\n', '\r')
private val HEX = "0123456789abcdef"
private const val MAX_NESTING = 64
private const val MAX_FEATURES = 16
private val FEATURE = Regex("[a-z0-9]{1,32}")

class ChatCodecImpl : ChatCodec {
    override fun encode(event: ChatEvent, limits: CodecLimits): CodecResult<ByteArray> {
        return try {
            validateContent(event.content)
            val bytes = buildJson(event, limits.maxBytes)
            if (bytes.size > limits.maxBytes || isGroupControl(event.content) && bytes.size > GROUP_CONTROL_MAX_BYTES) CodecResult.Rejected(CodecError.Oversize)
            else CodecResult.Value(bytes)
        } catch (e: CodecFailure) {
            CodecResult.Rejected(e.error)
        } catch (_: CharacterCodingException) {
            CodecResult.Rejected(CodecError.Invalid)
        }
    }

    override fun decode(bytes: ByteArray, limits: CodecLimits): CodecResult<ChatEvent> {
        return try {
            if (bytes.size > limits.maxBytes) {
                CodecResult.Rejected(CodecError.Oversize)
            } else {
                val text = UTF8.newDecoder().apply {
                    onMalformedInput(CodingErrorAction.REPORT)
                    onUnmappableCharacter(CodingErrorAction.REPORT)
                }.decode(ByteBuffer.wrap(bytes)).toString()
                val json = Parser(text, minOf(limits.maxDepth, MAX_NESTING)).parse()
                val result = validate(json)
                if (result is CodecResult.Value && isGroupControl(result.value.content) &&
                    bytes.size > GROUP_CONTROL_MAX_BYTES
                ) CodecResult.Rejected(CodecError.Oversize) else result
            }
        } catch (e: CodecFailure) {
            CodecResult.Rejected(e.error)
        } catch (_: CharacterCodingException) {
            CodecResult.Rejected(CodecError.Invalid)
        }
    }

    private fun buildJson(event: ChatEvent, maxBytes: Int): ByteArray {
        val sb = StringBuilder()
        sb.append('{')
        writeField(sb, "v")
        sb.append(':')
        sb.append(WIRE_VERSION)
        sb.append(',')
        writeField(sb, "type")
        sb.append(':')
        writeString(sb, typeOf(event.content))
        sb.append(',')
        writeField(sb, "id")
        sb.append(':')
        writeString(sb, event.id.toString())
        sb.append(',')
        writeField(sb, "created_at")
        sb.append(':')
        writeString(sb, event.createdAt.toString())
        sb.append(',')
        writeField(sb, "content")
        sb.append(':')
        sb.append('{')
        when (val content = event.content) {
            is ChatContent.Text -> {
                writeString(sb, "text")
                sb.append(':')
                writeString(sb, content.text, maxBytes)
                content.replyTo?.let {
                    sb.append(',')
                    writeField(sb, "reply_to")
                    sb.append(':')
                    writeString(sb, it.toString())
                }
            }
            is ChatContent.Receipt -> {
                writeString(sb, "for_message_id")
                sb.append(':')
                writeString(sb, content.forMessageId.toString())
            }
            is ChatContent.Profile -> {
                writeString(sb, "revision")
                sb.append(':')
                sb.append(content.revision)
                sb.append(',')
                writeField(sb, "display_name")
                sb.append(':')
                writeString(sb, content.displayName)
                if (content.features.isNotEmpty()) {
                    sb.append(',')
                    writeFeatures(sb, content.features)
                }
            }
            is ChatContent.Features -> writeFeatures(sb, content.features)
            is ChatContent.FileOffer -> {
                content.group?.let {
                    writeField(sb, "group_id"); sb.append(':'); writeString(sb, it.groupId); sb.append(',')
                    writeField(sb, "message_id"); sb.append(':'); writeString(sb, it.messageId.toString()); sb.append(',')
                }
                writeField(sb, "transfer_id"); sb.append(':'); writeString(sb, content.transferId.toString()); sb.append(',')
                writeField(sb, "name"); sb.append(':'); writeString(sb, content.name); sb.append(',')
                writeField(sb, "media_type"); sb.append(':'); writeString(sb, content.mediaType); sb.append(',')
                writeField(sb, "size"); sb.append(':'); sb.append(content.size)
            }
            is ChatContent.FileAccept -> {
                writeField(sb, "transfer_id"); sb.append(':'); writeString(sb, content.transferId.toString()); sb.append(',')
                writeField(sb, "max_frame"); sb.append(':'); sb.append(content.maxFrame)
            }
            is ChatContent.FileFlow -> {
                writeField(sb, "transfer_id"); sb.append(':'); writeString(sb, content.transferId.toString()); sb.append(',')
                writeField(sb, "seq"); sb.append(':'); sb.append(content.seq); sb.append(',')
                writeField(sb, "state"); sb.append(':'); writeString(sb, content.state.wire)
            }
            is ChatContent.FileCancel -> {
                writeField(sb, "transfer_id")
                sb.append(':')
                writeString(sb, content.transferId.toString())
                sb.append(',')
                writeField(sb, "reason")
                sb.append(':')
                writeString(sb, content.reason.wire)
            }
            is ChatContent.GroupInvite -> {
                writeDescriptor(sb, content.group)
                content.name?.let { sb.append(','); writeField(sb, "name"); sb.append(':'); writeString(sb, it) }
                if (content.memberNames.isNotEmpty()) {
                    sb.append(',')
                    writeField(sb, "member_names")
                    sb.append(":[")
                    content.memberNames.sortedBy { it.member }.forEachIndexed { index, entry ->
                        if (index > 0) sb.append(',')
                        sb.append('{')
                        writeMember(sb, "member", entry.member); sb.append(',')
                        writeMember(sb, "name", entry.name)
                        sb.append('}')
                    }
                    sb.append(']')
                }
            }
            is ChatContent.GroupVote -> {
                writeDescriptor(sb, content.group); sb.append(',')
                writeMember(sb, "decision", content.decision.wire)
            }
            is ChatContent.GroupEnd -> {
                writeMember(sb, "group_id", content.groupId); sb.append(',')
                writeMember(sb, "kind", content.kind.wire)
            }
            is ChatContent.GroupText -> {
                writeMember(sb, "group_id", content.groupId); sb.append(',')
                writeField(sb, "text"); sb.append(':'); writeString(sb, content.text, maxBytes)
                content.replyTo?.let {
                    sb.append(',')
                    writeField(sb, "reply_to")
                    sb.append(":{")
                    writeMember(sb, "sender", it.sender); sb.append(',')
                    writeMember(sb, "message_id", it.messageId.toString())
                    sb.append('}')
                }
            }
            is ChatContent.GroupReceipt -> {
                writeMember(sb, "group_id", content.groupId); sb.append(',')
                writeMember(sb, "for_message_id", content.forMessageId.toString())
            }
            is ChatContent.Reaction -> {
                content.groupId?.let { writeMember(sb, "group_id", it); sb.append(',') }
                writeMember(sb, "message_id", content.messageId.toString()); sb.append(',')
                writeMember(sb, "author", content.author); sb.append(',')
                writeField(sb, "seq"); sb.append(':'); sb.append(content.seq); sb.append(',')
                // Empty for a removal.
                writeMember(sb, "emoji", content.emoji.orEmpty())
            }
            is ChatContent.GroupControlAck -> {
                writeMember(sb, "group_id", content.groupId); sb.append(',')
                writeMember(sb, "for_event_id", content.forEventId.toString())
            }
        }
        sb.append('}')
        sb.append('}')
        return strictUtf8(sb.toString())
    }

    private fun typeOf(content: ChatContent): String = when (content) {
        is ChatContent.Text -> "text.v1"
        is ChatContent.Receipt -> if (content.kind == ChatContent.Receipt.Kind.Delivered) "receipt.delivered.v1" else "receipt.read.v1"
        is ChatContent.Profile -> "profile.v1"
        is ChatContent.Features -> "features.v1"
        is ChatContent.FileCancel -> "file.cancel.v1"
        is ChatContent.FileOffer -> if (content.group == null) "file.offer.v1" else "group.file.offer.v1"
        is ChatContent.FileAccept -> "file.accept.v1"
        is ChatContent.FileFlow -> "file.flow.v1"
        is ChatContent.GroupInvite -> "group.invite.v1"
        is ChatContent.GroupVote -> "group.vote.v1"
        is ChatContent.GroupEnd -> "group.end.v1"
        is ChatContent.GroupText -> "group.text.v1"
        is ChatContent.GroupReceipt -> if (content.kind == ChatContent.Receipt.Kind.Delivered) {
            "group.receipt.delivered.v1"
        } else {
            "group.receipt.read.v1"
        }
        is ChatContent.GroupControlAck -> "group.control_ack.v1"
        is ChatContent.Reaction -> if (content.groupId == null) "reaction.v1" else "group.reaction.v1"
    }

    private fun isGroupControl(content: ChatContent): Boolean = content is ChatContent.GroupInvite ||
        content is ChatContent.GroupVote || content is ChatContent.GroupEnd || content is ChatContent.GroupControlAck

    private fun writeMember(sb: StringBuilder, name: String, value: String) {
        writeField(sb, name)
        sb.append(':')
        writeString(sb, value)
    }

    private fun writeDescriptor(sb: StringBuilder, group: GroupDescriptor) {
        writeMember(sb, "group_id", group.groupId); sb.append(',')
        writeMember(sb, "creator", group.creator); sb.append(',')
        writeMember(sb, "nonce", group.nonce.toString()); sb.append(',')
        writeField(sb, "members")
        sb.append(":[")
        group.members.forEachIndexed { index, member ->
            if (index > 0) sb.append(',')
            writeString(sb, member)
        }
        sb.append(']')
    }

    private fun invalid(): Nothing = throw CodecFailure(CodecError.Invalid)

    private fun requiredString(entries: Map<String, Json>, key: String): String = stringMember(entries, key) ?: invalid()

    private fun hex64(entries: Map<String, Json>, key: String): String =
        requiredString(entries, key).takeIf(::isFingerprint) ?: invalid()

    /** The descriptor, accepted only when its stated group ID is the one its fields give. */
    private fun descriptor(entries: Map<String, Json>): GroupDescriptor {
        val list = (entries["members"] as? Json.Arr)?.list ?: invalid()
        if (list.size > GROUP_MAX_MEMBERS) invalid()
        val members = list.map { (it as? Json.Str)?.value ?: invalid() }
        val nonce = uuidMember(entries, "nonce") ?: invalid()
        val group = GroupDescriptor.of(requiredString(entries, "creator"), nonce, members) ?: invalid()
        if (group.groupId != requiredString(entries, "group_id")) invalid()
        return group
    }

    private fun validName(name: String) = name.isNotEmpty() && utf8ByteCount(name) <= GROUP_NAME_MAX_BYTES

    private fun memberNames(value: Json?, group: GroupDescriptor): List<MemberName> {
        if (value == null) return emptyList()
        val list = (value as? Json.Arr)?.list ?: invalid()
        if (list.size > GROUP_MAX_MEMBERS) invalid()
        val names = list.map {
            val entry = (it as? Json.Obj)?.entries ?: invalid()
            MemberName(requiredString(entry, "member"), requiredString(entry, "name"))
        }
        validateNames(names, group)
        return names
    }

    private fun validateNames(names: List<MemberName>, group: GroupDescriptor) {
        if (names.map { it.member }.toSet().size != names.size) invalid()
        if (!names.all { it.member in group.members && validName(it.name) }) invalid()
    }

    private fun groupReply(value: Json?): GroupReply? {
        if (value == null) return null
        val entry = (value as? Json.Obj)?.entries ?: invalid()
        return GroupReply(hex64(entry, "sender"), uuidMember(entry, "message_id") ?: invalid())
    }

    private fun writeFeatures(sb: StringBuilder, features: List<String>) {
        writeField(sb, "features")
        sb.append(":[")
        features.forEachIndexed { index, feature ->
            if (index > 0) sb.append(',')
            writeString(sb, feature)
        }
        sb.append(']')
    }

    /** Ignorable: anything that is not a short list of short tokens is treated as absent. */
    private fun features(value: Json?): List<String> {
        val list = (value as? Json.Arr)?.list ?: return emptyList()
        if (list.size > MAX_FEATURES) return emptyList()
        return list.mapNotNull { (it as? Json.Str)?.value?.takeIf(FEATURE::matches) }
    }

    private fun validateContent(content: ChatContent) {
        when (content) {
            is ChatContent.Text -> if (content.text.isEmpty()) throw CodecFailure(CodecError.Invalid)
            is ChatContent.Profile -> {
                if (content.revision < 0) throw CodecFailure(CodecError.Invalid)
                if (content.displayName.length !in 1..256) throw CodecFailure(CodecError.Invalid)
                if (utf8ByteCount(content.displayName) > 256) throw CodecFailure(CodecError.Invalid)
            }
            is ChatContent.Receipt, is ChatContent.FileCancel -> Unit
            is ChatContent.FileOffer -> if (content.size <= 0 || utf8ByteCount(content.name) !in 1..255 ||
                utf8ByteCount(content.mediaType) !in 1..255 || content.group?.let { isFingerprint(it.groupId) } == false
            ) throw CodecFailure(CodecError.Invalid)
            is ChatContent.FileAccept -> if (content.maxFrame <= 0) throw CodecFailure(CodecError.Invalid)
            is ChatContent.FileFlow -> if (content.seq <= 0) throw CodecFailure(CodecError.Invalid)
            is ChatContent.Features ->
                if (content.features.size !in 1..MAX_FEATURES || !content.features.all(FEATURE::matches)) {
                    throw CodecFailure(CodecError.Invalid)
                }
            is ChatContent.GroupInvite -> {
                content.name?.let { if (!validName(it)) invalid() }
                validateNames(content.memberNames, content.group)
            }
            is ChatContent.GroupVote -> Unit
            is ChatContent.GroupEnd -> if (!isFingerprint(content.groupId)) invalid()
            is ChatContent.GroupText -> {
                if (!isFingerprint(content.groupId) || content.text.isEmpty()) invalid()
                content.replyTo?.let { if (!isFingerprint(it.sender)) invalid() }
            }
            is ChatContent.GroupReceipt -> if (!isFingerprint(content.groupId)) invalid()
            is ChatContent.GroupControlAck -> if (!isFingerprint(content.groupId)) invalid()
            is ChatContent.Reaction -> {
                if (content.seq <= 0 || !isFingerprint(content.author)) invalid()
                if (content.emoji != null && !isSingleEmoji(content.emoji)) invalid()
                if (content.groupId != null && !isFingerprint(content.groupId)) invalid()
            }
        }
    }

    private fun validate(json: Json): CodecResult<ChatEvent> = try {
        val obj = if (json is Json.Obj) json else throw CodecFailure(CodecError.Invalid)
        val entries = obj.entries

        val v = entries["v"] ?: throw CodecFailure(CodecError.Invalid)
        val vInt = (v as? Json.Num)?.text?.toLongOrNull() ?: throw CodecFailure(CodecError.Invalid)
        if (vInt != WIRE_VERSION.toLong()) throw CodecFailure(CodecError.Unsupported)

        val type = entries["type"] ?: throw CodecFailure(CodecError.Invalid)
        val typeName = (type as? Json.Str)?.value ?: throw CodecFailure(CodecError.Invalid)

        val id = stringMember(entries, "id")?.let { parseCanonicalUuid(it) } ?: throw CodecFailure(CodecError.Invalid)
        val createdAt = stringMember(entries, "created_at")?.let { Instant.parse(it) } ?: throw CodecFailure(CodecError.Invalid)

        val contentJson = entries["content"] ?: throw CodecFailure(CodecError.Invalid)
        val content = (contentJson as? Json.Obj) ?: throw CodecFailure(CodecError.Invalid)

        val event = when (typeName) {
            "text.v1" -> {
                val text = stringMember(content.entries, "text") ?: throw CodecFailure(CodecError.Invalid)
                if (text.isEmpty()) throw CodecFailure(CodecError.Invalid)
                val replyTo = entriesOptionalUuid(content.entries, "reply_to")
                ChatEvent(id, createdAt, ChatContent.Text(text, replyTo))
            }
            "receipt.delivered.v1" -> {
                val forMessageId = uuidMember(content.entries, "for_message_id") ?: throw CodecFailure(CodecError.Invalid)
                ChatEvent(id, createdAt, ChatContent.Receipt(forMessageId, ChatContent.Receipt.Kind.Delivered))
            }
            "receipt.read.v1" -> {
                val forMessageId = uuidMember(content.entries, "for_message_id") ?: throw CodecFailure(CodecError.Invalid)
                ChatEvent(id, createdAt, ChatContent.Receipt(forMessageId, ChatContent.Receipt.Kind.Read))
            }
            "profile.v1" -> {
                val revision = (content.entries["revision"] as? Json.Num)?.text?.toLongOrNull() ?: throw CodecFailure(CodecError.Invalid)
                if (revision < 0) throw CodecFailure(CodecError.Invalid)
                val displayName = stringMember(content.entries, "display_name") ?: throw CodecFailure(CodecError.Invalid)
                if (displayName.isEmpty()) throw CodecFailure(CodecError.Invalid)
                if (utf8ByteCount(displayName) > 256) throw CodecFailure(CodecError.Invalid)
                ChatEvent(id, createdAt, ChatContent.Profile(revision, displayName, features(content.entries["features"])))
            }
            "features.v1" -> {
                val list = features(content.entries["features"])
                if (list.isEmpty()) throw CodecFailure(CodecError.Invalid)
                ChatEvent(id, createdAt, ChatContent.Features(list))
            }
            "file.offer.v1", "group.file.offer.v1" -> {
                val group = if (typeName == "file.offer.v1") null else ChatContent.GroupFile(
                    requiredString(content.entries, "group_id"), uuidMember(content.entries, "message_id") ?: invalid(),
                )
                val transfer = uuidMember(content.entries, "transfer_id") ?: throw CodecFailure(CodecError.Invalid)
                val name = stringMember(content.entries, "name") ?: throw CodecFailure(CodecError.Invalid)
                val type = stringMember(content.entries, "media_type") ?: throw CodecFailure(CodecError.Invalid)
                val size = (content.entries["size"] as? Json.Num)?.text?.toLongOrNull() ?: throw CodecFailure(CodecError.Invalid)
                val offer = ChatContent.FileOffer(transfer, name, type, size, group)
                validateContent(offer)
                ChatEvent(id, createdAt, offer)
            }
            "file.accept.v1" -> {
                val transfer = uuidMember(content.entries, "transfer_id") ?: throw CodecFailure(CodecError.Invalid)
                val max = (content.entries["max_frame"] as? Json.Num)?.text?.toLongOrNull() ?: throw CodecFailure(CodecError.Invalid)
                val accept = ChatContent.FileAccept(transfer, max)
                validateContent(accept)
                ChatEvent(id, createdAt, accept)
            }
            "file.flow.v1" -> {
                val transfer = uuidMember(content.entries, "transfer_id") ?: throw CodecFailure(CodecError.Invalid)
                val seq = (content.entries["seq"] as? Json.Num)?.text?.toLongOrNull() ?: throw CodecFailure(CodecError.Invalid)
                val wire = stringMember(content.entries, "state")
                val state = ChatContent.FileFlow.State.entries.firstOrNull { it.wire == wire }
                    ?: throw CodecFailure(CodecError.Invalid)
                val flow = ChatContent.FileFlow(transfer, seq, state)
                validateContent(flow)
                ChatEvent(id, createdAt, flow)
            }
            "file.cancel.v1" -> {
                val transfer = uuidMember(content.entries, "transfer_id") ?: throw CodecFailure(CodecError.Invalid)
                val wire = stringMember(content.entries, "reason")
                val reason = ChatContent.FileCancel.Reason.entries.firstOrNull { it.wire == wire }
                    ?: throw CodecFailure(CodecError.Invalid)
                ChatEvent(id, createdAt, ChatContent.FileCancel(transfer, reason))
            }
            "group.invite.v1" -> {
                val group = descriptor(content.entries)
                val name = when (val value = content.entries["name"]) {
                    null -> null
                    is Json.Str -> value.value.takeIf(::validName) ?: invalid()
                    else -> invalid()
                }
                val names = memberNames(content.entries["member_names"], group)
                ChatEvent(id, createdAt, ChatContent.GroupInvite(group, name, names))
            }
            "group.vote.v1" -> {
                val group = descriptor(content.entries)
                val wire = requiredString(content.entries, "decision")
                val decision = ChatContent.GroupVote.Decision.entries.firstOrNull { it.wire == wire } ?: invalid()
                ChatEvent(id, createdAt, ChatContent.GroupVote(group, decision))
            }
            "group.end.v1" -> {
                val wire = requiredString(content.entries, "kind")
                val kind = ChatContent.GroupEnd.Kind.entries.firstOrNull { it.wire == wire } ?: invalid()
                ChatEvent(id, createdAt, ChatContent.GroupEnd(hex64(content.entries, "group_id"), kind))
            }
            "group.text.v1" -> {
                val text = requiredString(content.entries, "text")
                if (text.isEmpty()) invalid()
                val reply = groupReply(content.entries["reply_to"])
                ChatEvent(id, createdAt, ChatContent.GroupText(hex64(content.entries, "group_id"), text, reply))
            }
            "group.receipt.delivered.v1", "group.receipt.read.v1" -> {
                val kind = if (typeName == "group.receipt.read.v1") {
                    ChatContent.Receipt.Kind.Read
                } else {
                    ChatContent.Receipt.Kind.Delivered
                }
                val target = uuidMember(content.entries, "for_message_id") ?: invalid()
                ChatEvent(id, createdAt, ChatContent.GroupReceipt(hex64(content.entries, "group_id"), target, kind))
            }
            "reaction.v1", "group.reaction.v1" -> {
                val seq = (content.entries["seq"] as? Json.Num)?.text?.toLongOrNull() ?: invalid()
                val reaction = ChatContent.Reaction(
                    uuidMember(content.entries, "message_id") ?: invalid(), requiredString(content.entries, "author"),
                    requiredString(content.entries, "emoji").ifEmpty { null }, seq,
                    if (typeName == "reaction.v1") null else requiredString(content.entries, "group_id"),
                )
                validateContent(reaction)
                ChatEvent(id, createdAt, reaction)
            }
            "group.control_ack.v1" -> {
                val target = uuidMember(content.entries, "for_event_id") ?: invalid()
                ChatEvent(id, createdAt, ChatContent.GroupControlAck(hex64(content.entries, "group_id"), target))
            }
            else -> throw CodecFailure(CodecError.Unsupported)
        }
        CodecResult.Value(event)
    } catch (e: CodecFailure) {
        CodecResult.Rejected(e.error)
    } catch (_: DateTimeParseException) {
        CodecResult.Rejected(CodecError.Invalid)
    }

    private fun stringMember(entries: Map<String, Json>, key: String): String? =
        (entries[key] as? Json.Str)?.value

    private fun uuidMember(entries: Map<String, Json>, key: String): UUID? =
        stringMember(entries, key)?.let { parseCanonicalUuid(it) }

    private fun entriesOptionalUuid(entries: Map<String, Json>, key: String): UUID? =
        when (val value = entries[key]) {
            null -> null
            is Json.Str -> parseCanonicalUuid(value.value) ?: throw CodecFailure(CodecError.Invalid)
            else -> throw CodecFailure(CodecError.Invalid)
        }

    private fun parseCanonicalUuid(value: String): UUID? =
        try { UUID.fromString(value).takeIf { it.toString() == value } } catch (e: IllegalArgumentException) { null }

    private fun writeField(sb: StringBuilder, name: String) {
        sb.append('"')
        sb.append(name)
        sb.append('"')
    }

    private fun writeString(sb: StringBuilder, value: String, maxBytes: Int = Int.MAX_VALUE) {
        sb.append('"')
        for (ch in value) {
            // Each UTF-16 code unit contributes at least one byte to valid UTF-8 output.
            if (sb.length >= maxBytes) throw CodecFailure(CodecError.Oversize)
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\u0008' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code <= 0x1F) sb.append("\\u${HEX[(ch.code shr 12) and 0xF]}${HEX[(ch.code shr 8) and 0xF]}${HEX[(ch.code shr 4) and 0xF]}${HEX[ch.code and 0xF]}")
                else sb.append(ch)
            }
        }
        sb.append('"')
    }

    private fun strictUtf8(text: String): ByteArray {
        val buffer = UTF8.newEncoder().apply {
            onMalformedInput(CodingErrorAction.REPORT)
            onUnmappableCharacter(CodingErrorAction.REPORT)
        }.encode(CharBuffer.wrap(text))
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }
}

private class CodecFailure(val error: CodecError) : Exception()

internal fun utf8ByteCount(text: String): Int {
    var count = 0
    var i = 0
    while (i < text.length) {
        val cp = text[i].code
        count += when {
            cp < 0x80 -> 1
            cp < 0x800 -> 2
            cp in 0xD800..0xDBFF -> {
                if (i + 1 < text.length && text[i + 1].code in 0xDC00..0xDFFF) i++
                4
            }
            else -> 3
        }
        i++
    }
    return count
}

private sealed class Json {
    class Obj(val entries: LinkedHashMap<String, Json>) : Json()
    class Arr(val list: List<Json>) : Json()
    class Str(val value: String) : Json()
    class Num(val text: String) : Json()
    class Bool(val value: Boolean) : Json()
    object Nul : Json()
}

private class Parser(private val source: String, private val maxDepth: Int) {
    private var pos = 0
    private val n = source.length

    fun parse(): Json {
        whitespace()
        val value = value(1)
        whitespace()
        if (pos != n) throw CodecFailure(CodecError.Invalid)
        return value
    }

    private fun value(depth: Int): Json {
        if (pos >= n) throw CodecFailure(CodecError.Invalid)
        return when (source[pos]) {
            '{' -> objectAt(depth)
            '[' -> arrayAt(depth)
            '"' -> string()
            't' -> literal("true", Json.Bool(true))
            'f' -> literal("false", Json.Bool(false))
            'n' -> literal("null", Json.Nul)
            else -> number()
        }
    }

    private fun objectAt(depth: Int): Json {
        if (depth > maxDepth) throw CodecFailure(CodecError.Invalid)
        pos++
        whitespace()
        val entries = LinkedHashMap<String, Json>()
        if (peek() == '}') { pos++; return Json.Obj(entries) }
        while (true) {
            whitespace()
            val key = string()
            whitespace()
            expect(':')
            pos++
            whitespace()
            val element = value(depth + 1)
            if (entries.put(key.value, element) != null) throw CodecFailure(CodecError.Invalid)
            whitespace()
            when (val ch = peek()) {
                ',' -> { pos++; continue }
                '}' -> { pos++; return Json.Obj(entries) }
                else -> throw CodecFailure(CodecError.Invalid)
            }
        }
    }

    private fun arrayAt(depth: Int): Json {
        if (depth > maxDepth) throw CodecFailure(CodecError.Invalid)
        pos++
        whitespace()
        val list = mutableListOf<Json>()
        if (peek() == ']') { pos++; return Json.Arr(list) }
        while (true) {
            whitespace()
            list.add(value(depth + 1))
            whitespace()
            when (val ch = peek()) {
                ',' -> { pos++; continue }
                ']' -> { pos++; return Json.Arr(list) }
                else -> throw CodecFailure(CodecError.Invalid)
            }
        }
    }

    private fun string(): Json.Str {
        expect('"')
        pos++
        val sb = StringBuilder()
        while (true) {
            if (pos >= n) throw CodecFailure(CodecError.Invalid)
            val ch = source[pos]
            pos++
            when {
                ch == '"' -> return Json.Str(sb.toString())
                ch == '\\' -> sb.append(escapeSequence())
                ch.code <= 0x1F -> throw CodecFailure(CodecError.Invalid)
                else -> sb.append(ch)
            }
        }
    }

    private fun escapeSequence(): String {
        if (pos >= n) throw CodecFailure(CodecError.Invalid)
        val ch = source[pos]
        pos++
        return when {
            ch == '"' -> "\""
            ch == '\\' -> "\\"
            ch == '/' -> "/"
            ch == 'b' -> "\b"
            ch == 'f' -> "\u000c"
            ch == 'n' -> "\n"
            ch == 'r' -> "\r"
            ch == 't' -> "\t"
            ch == 'u' -> unicodeEscape()
            else -> throw CodecFailure(CodecError.Invalid)
        }
    }

    private fun unicodeEscape(): String {
        val code = hex4() ?: throw CodecFailure(CodecError.Invalid)
        return if (code.code in 0xD800..0xDBFF) {
            val low = surrogateLow() ?: throw CodecFailure(CodecError.Invalid)
            String(Character.toChars(Character.toCodePoint(code, low)))
        } else {
            if (code.code in 0xDC00..0xDFFF) throw CodecFailure(CodecError.Invalid)
            String(Character.toChars(code.code))
        }
    }

    private fun surrogateLow(): Char? {
        if (pos >= n || source[pos] != '\\') return null
        pos++
        if (pos >= n || source[pos] != 'u') return null
        pos++
        return hex4()?.takeIf { it.code in 0xDC00..0xDFFF }
    }

    private fun hex4(): Char? {
        if (pos + 4 > n) return null
        var code = 0
        for (i in 0 until 4) {
            val digit = hexDigit(source[pos + i]) ?: return null
            code = code shl 4 or digit
        }
        pos += 4
        return code.toChar()
    }

    private fun hexDigit(ch: Char): Int? = when {
        ch in '0'..'9' -> ch.code - '0'.code
        ch in 'a'..'f' -> ch.code - 'a'.code + 10
        ch in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> null
    }

    private fun number(): Json.Num {
        val start = pos
        if (peek() == '-') pos++
        if (peek() == '0') {
            pos++
            if (peek() in '0'..'9') throw CodecFailure(CodecError.Invalid)
        } else {
            digits()
        }
        if (peek() == '.') {
            pos++
            digits()
        }
        if (peek() == 'e' || peek() == 'E') {
            pos++
            if (peek() == '+' || peek() == '-') pos++
            digits()
        }
        return Json.Num(source.substring(start, pos))
    }

    private fun digits() {
        if (peek() !in '0'..'9') throw CodecFailure(CodecError.Invalid)
        while (peek() in '0'..'9') pos++
    }

    private fun literal(text: String, value: Json): Json {
        for (ch in text) {
            if (pos >= n || source[pos] != ch) throw CodecFailure(CodecError.Invalid)
            pos++
        }
        if (pos < n && source[pos] !in JSON_WHITESPACE && source[pos] !in setOf(',', '}', ']')) throw CodecFailure(CodecError.Invalid)
        return value
    }

    private fun expect(expected: Char) {
        if (pos >= n || source[pos] != expected) throw CodecFailure(CodecError.Invalid)
    }

    private fun peek(): Char = if (pos < n) source[pos] else throw CodecFailure(CodecError.Invalid)

    private fun whitespace() {
        while (pos < n && source[pos] in JSON_WHITESPACE) pos++
    }
}

fun createChatCodec(): ChatCodec = ChatCodecImpl()

/** A compact UTF-8 JSON object of string members, escaped as the event codec does. */
fun encodeFlatObject(members: Map<String, String>): ByteArray {
    val sb = StringBuilder("{")
    members.entries.forEachIndexed { index, (key, value) ->
        if (index > 0) sb.append(',')
        appendString(sb, key)
        sb.append(':')
        appendString(sb, value)
    }
    return sb.append('}').toString().toByteArray(UTF8)
}

/** Strict parse of an object whose members are all strings; null for anything else. */
fun parseFlatObject(bytes: ByteArray): Map<String, String>? = try {
    val text = UTF8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
    (Parser(text, 2).parse() as? Json.Obj)?.entries
        ?.let { entries -> entries.mapValues { (it.value as? Json.Str)?.value ?: return null } }
} catch (_: CodecFailure) {
    null
} catch (_: CharacterCodingException) {
    null
}

private fun appendString(sb: StringBuilder, value: String) {
    sb.append('"')
    for (ch in value) {
        when {
            ch == '"' -> sb.append("\\\"")
            ch == '\\' -> sb.append("\\\\")
            ch.code <= 0x1F -> sb.append("\\u00").append(HEX[ch.code shr 4]).append(HEX[ch.code and 0xF])
            else -> sb.append(ch)
        }
    }
    sb.append('"')
}
