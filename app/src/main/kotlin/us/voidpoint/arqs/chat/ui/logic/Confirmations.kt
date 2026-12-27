package us.voidpoint.arqs.chat.ui.logic

/** How long a message that only confirms success stays. */
const val CONFIRMATION_MS = 5_000L

private val CONFIRMATIONS = setOf("File saved.", "Picture saved.", "Saved.", "Pairing file saved.")

/** Whether [message] reports that something worked, so that it may close by itself. */
fun confirms(message: String): Boolean = message in CONFIRMATIONS
