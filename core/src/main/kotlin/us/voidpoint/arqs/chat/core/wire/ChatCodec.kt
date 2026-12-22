package us.voidpoint.arqs.chat.core.wire

import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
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

class ChatCodecImpl : ChatCodec {
    override fun encode(event: ChatEvent, limits: CodecLimits): CodecResult<ByteArray> {
        return try {
            validateContent(event.content)
            val bytes = buildJson(event, limits.maxBytes)
            if (bytes.size > limits.maxBytes) CodecResult.Rejected(CodecError.Oversize)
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
                validate(json)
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
    }

    private fun validateContent(content: ChatContent) {
        when (content) {
            is ChatContent.Text -> if (content.text.isEmpty()) throw CodecFailure(CodecError.Invalid)
            is ChatContent.Profile -> {
                if (content.revision < 0) throw CodecFailure(CodecError.Invalid)
                if (content.displayName.length !in 1..256) throw CodecFailure(CodecError.Invalid)
                if (utf8ByteCount(content.displayName) > 256) throw CodecFailure(CodecError.Invalid)
            }
            is ChatContent.Receipt -> Unit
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
                ChatEvent(id, createdAt, ChatContent.Profile(revision, displayName))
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
