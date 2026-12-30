package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/*
 * The two ways to put words on screen; CopyableTextTest enforces it. [Text] can be selected and
 * copied and is what to use. [Label] is for the words on a button or menu item, for field labels, and
 * inside a message bubble, where the bubble's own gestures apply.
 */

/** True inside [Selectable], where one selection covers everything. */
private val LocalInSelection = compositionLocalOf { false }

/**
 * One selection for a whole screen or dialog. Dragging covers several texts, "Select all" covers
 * everything composed, a tap elsewhere clears it, and Back clears it before it does anything else.
 */
@Composable
fun Selectable(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    // The container takes focus itself when a selection starts in it; a focused text field inside it
    // does not count. Focus can come straight back after being cleared, so clearing is remembered
    // until the next long press.
    var focused by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var inner by remember { mutableStateOf(false) }
    val selecting = (focused || inner) && !dismissed
    val clear = {
        dismissed = true
        clearing = true
        focus.clearFocus()
        clearing = false
    }
    SelectionContainer(
        modifier.onFocusChanged {
            if (it.isFocused && !focused && !clearing) dismissed = false
            focused = it.isFocused
        }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // Null while the finger is still down after the long-press time.
                val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    listOf(waitForUpOrCancellation(PointerEventPass.Initial))
                }
                if (ended == null) {
                    dismissed = false
                    return@awaitEachGesture
                }
                // A tap anywhere else clears the selection, and still does what it was meant to do.
                val up = ended.single() ?: return@awaitEachGesture
                if ((focused || inner) && !dismissed && (up.position - down.position).getDistance() < viewConfiguration.touchSlop) {
                    clear()
                }
            }
        },
    ) {
        CompositionLocalProvider(
            LocalInSelection provides true,
            LocalOwnSelection provides { has: Boolean ->
                if (has && !inner && !clearing) dismissed = false
                inner = has
            },
            content = content,
        )
    }
    // Registered after the content's own handlers, so it is asked first.
    BackHandler(selecting, clear)
}

/** A container whose own selection replaces the screen's, as a message bubble's does. */
@Composable
fun OwnSelection(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    // The screen is told, so that a tap elsewhere and Back clear this selection too.
    val report = rememberUpdatedState(LocalOwnSelection.current)
    val has = remember { booleanArrayOf(false) }
    DisposableEffect(Unit) { onDispose { if (has[0]) report.value(false) } }
    SelectionContainer(
        modifier.onFocusChanged {
            if (it.hasFocus != has[0]) {
                has[0] = it.hasFocus
                report.value(it.hasFocus)
            }
        },
    ) {
        CompositionLocalProvider(LocalInSelection provides false, content = content)
    }
}

private val LocalOwnSelection = compositionLocalOf<(Boolean) -> Unit> { {} }

/** Text that holding selects. A tap still reaches whatever contains it. */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null,
) {
    val words = @Composable { place: Modifier ->
        androidx.compose.material3.Text(
            text, place, color = color, style = style, maxLines = maxLines, overflow = overflow, textAlign = textAlign,
        )
    }
    if (LocalInSelection.current) words(modifier) else SelectionContainer(modifier) { words(Modifier) }
}

@Composable
fun Label(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null,
) = Unselected {
    androidx.compose.material3.Text(
        text, modifier, color = color, style = style, maxLines = maxLines, overflow = overflow, textAlign = textAlign,
    )
}

@Composable
fun Label(text: AnnotatedString, modifier: Modifier = Modifier) =
    Unselected { androidx.compose.material3.Text(text, modifier) }

@Composable
private fun Unselected(content: @Composable () -> Unit) {
    if (LocalInSelection.current) DisableSelection(content) else content()
}

/** A full screen or floating window of its own. */
@Composable
fun Window(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) = Dialog(onDismissRequest, properties) {
    OwnTextMenu {
        // Nor may its text join the selection of the window behind, for the same reason.
        DisableSelection {
            CompositionLocalProvider(LocalInSelection provides false, LocalOwnSelection provides {}, content = content)
        }
    }
}

/**
 * Every window needs a text menu of its own. What is composed in a new window would otherwise use the
 * one of the window behind, which cannot place itself by text in another window and crashes the app.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OwnTextMenu(content: @Composable () -> Unit) = CompositionLocalProvider(
    LocalTextContextMenuToolbarProvider provides null,
    LocalTextContextMenuDropdownProvider provides null,
    content = content,
)

/** A dialog is its own window, so it has its own selection. */
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) = androidx.compose.material3.AlertDialog(
    onDismissRequest, confirmButton, modifier, dismissButton,
    title = title?.let { { OwnTextMenu { Selectable { it() } } } },
    text = text?.let { { OwnTextMenu { Selectable { it() } } } },
)

/** A message from the app. It closes by itself; see [rememberClosing]. */
@Composable
fun NoticeBar(message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier, open: (() -> Unit)? = null) {
    val closing = rememberClosing(message, onDismiss)
    Surface(
        modifier.then(closing.whole).fillMaxWidth().padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = 4.dp,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f).then(closing.words).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
            val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)
            open?.let { TextButton(it, colors = colors) { Label("Open") } }
            TextButton(onDismiss, colors = colors) { Label("Dismiss") }
        }
    }
}
