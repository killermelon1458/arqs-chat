package us.voidpoint.arqs.chat.ui.logic

/** How long a short message stays, such as one that confirms success. */
const val CONFIRMATION_MS = 5_000L

/** Slow enough for a careful reader, who also has to notice the message first. */
private const val MS_PER_CHARACTER = 80L

/** How long [message] stays before it closes by itself: long enough to read it. */
fun messageTime(message: String): Long = maxOf(CONFIRMATION_MS, message.length * MS_PER_CHARACTER)
