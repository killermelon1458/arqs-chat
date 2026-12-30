package us.voidpoint.arqs.chat.ui

import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import us.voidpoint.arqs.chat.ui.logic.messageTime

/** Selecting text keeps a message this long; the selection has no end of its own. */
private const val SELECTING_MS = 60_000L

/** Where a message that closes by itself is touched, and where its words are. */
class ClosingParts(val whole: Modifier, val words: Modifier)

/**
 * Every message of the app closes by itself, unless the user has to act on it: then it is a [Notice]
 * with an action, or a dialog. The time starts again after a touch, and Android's setting for people
 * who need longer is followed.
 */
@Composable
fun rememberClosing(message: String, onClose: () -> Unit): ClosingParts {
    val accessibility = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var touched by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    val close by rememberUpdatedState(onClose)
    LaunchedEffect(message, touched, selecting) {
        if (touched) return@LaunchedEffect
        val time = messageTime(message).let { if (selecting) maxOf(it, SELECTING_MS) else it }
        delay(
            if (Build.VERSION.SDK_INT >= 29) {
                accessibility.getRecommendedTimeoutMillis(
                    time.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
                ).toLong()
            } else {
                time
            },
        )
        close()
    }
    return ClosingParts(
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touched = true
                try {
                    do { val event = awaitPointerEvent(PointerEventPass.Final) } while (event.changes.any { it.pressed })
                } finally {
                    touched = false
                }
            }
        },
        Modifier.onFocusChanged { selecting = it.hasFocus },
    )
}
