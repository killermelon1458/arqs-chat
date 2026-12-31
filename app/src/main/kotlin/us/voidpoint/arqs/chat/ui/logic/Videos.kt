package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.*

private val VIDEO_ENDINGS = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov", "avi", "ts")

/** By the type the sender gave or else the name; both are untrusted and only choose what is offered. */
fun isVideo(name: String, mediaType: String): Boolean = mediaType.startsWith("video/", ignoreCase = true) ||
    !mediaType.startsWith("audio/", ignoreCase = true) && name.substringAfterLast('.', "").lowercase() in VIDEO_ENDINGS

private val AUDIO_ENDINGS = setOf("mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "flac", "amr", "3ga")

fun isAudio(name: String, mediaType: String): Boolean = mediaType.startsWith("audio/", ignoreCase = true) ||
    !mediaType.startsWith("video/", ignoreCase = true) && name.substringAfterLast('.', "").lowercase() in AUDIO_ENDINGS

/** A video whose whole file is stored here: one that was sent, or one received to the end. */
fun canPlay(message: Message): Boolean {
    val attachment = message.attachment ?: return false
    return isVideo(attachment.name, attachment.mediaType) && storedWhole(message)
}

/** As [canPlay], for the player inside the chat. */
fun canPlayAudio(message: Message): Boolean {
    val attachment = message.attachment ?: return false
    return isAudio(attachment.name, attachment.mediaType) && storedWhole(message)
}

private fun storedWhole(message: Message): Boolean {
    val attachment = message.attachment ?: return false
    if (!attachment.available) return false
    return message.direction == Direction.Outgoing ||
        attachment.transfer.let { it == null || it.phase == TransferPhase.Done }
}

fun formatDuration(ms: Long): String {
    val seconds = (ms.coerceAtLeast(0) / 1000)
    val tail = "%02d".format(seconds % 60)
    return if (seconds < 3600) "${seconds / 60}:$tail"
    else "${seconds / 3600}:${"%02d".format(seconds / 60 % 60)}:$tail"
}

/** What to say about a video that opened but cannot be played whole, or null. */
fun videoTrouble(failed: Boolean, pictureUnplayable: Boolean, soundUnplayable: Boolean): String? = when {
    failed -> "This video cannot be played on this phone. The file may be damaged, or in a format this phone " +
        "does not support."
    pictureUnplayable && soundUnplayable -> "This phone cannot play this video's picture or sound."
    pictureUnplayable -> "This phone cannot play this video's picture."
    soundUnplayable -> "This phone cannot play this video's sound."
    else -> null
}
