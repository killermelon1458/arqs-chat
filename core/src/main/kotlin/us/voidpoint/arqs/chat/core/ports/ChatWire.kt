package us.voidpoint.arqs.chat.core.ports

import java.time.Instant
import java.util.UUID

sealed interface ChatContent {
    data class Text(val text: String, val replyTo: UUID?) : ChatContent
    data class Receipt(val forMessageId: UUID, val kind: Kind) : ChatContent {
        enum class Kind { Delivered, Read }
    }
    data class Profile(val revision: Long, val displayName: String) : ChatContent
}

data class ChatEvent(val id: UUID, val createdAt: Instant, val content: ChatContent)
data class CodecLimits(val maxBytes: Int, val maxDepth: Int) {
    init { require(maxBytes > 0 && maxDepth >= 2) }
}

enum class CodecError { Invalid, Oversize, Unsupported }

sealed interface CodecResult<out T> {
    data class Value<T>(val value: T) : CodecResult<T>
    data class Rejected(val error: CodecError) : CodecResult<Nothing>
}

interface ChatCodec {
    fun encode(event: ChatEvent, limits: CodecLimits): CodecResult<ByteArray>
    fun decode(bytes: ByteArray, limits: CodecLimits): CodecResult<ChatEvent>
}
