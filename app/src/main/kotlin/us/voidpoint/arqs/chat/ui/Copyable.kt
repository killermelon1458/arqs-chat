package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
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

/*
 * The two ways to put words on screen; CopyableTextTest enforces it. [Text] can be selected and
 * copied and is what to use. [Label] is for the words on a button or menu item, for field labels, and
 * inside a message bubble, where the bubble's own gestures apply.
 */

/**
 * The classic selection toolbar, which tells [Selectable] when something is selected and offers
 * "Select all". The newer context menu does neither through this interface.
 */
@OptIn(ExperimentalFoundationApi::class)
private val classicToolbar = run { ComposeFoundationFlags.isNewContextMenuEnabled = false }

/** True inside [Selectable], where one selection covers everything. */
private val LocalInSelection = compositionLocalOf { false }

/**
 * One selection for a whole screen or dialog. Dragging covers several texts, "Select all" covers
 * everything composed, a tap elsewhere clears it, and Back clears it before it does anything else.
 */
@Composable
fun Selectable(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    classicToolbar
    val focus = LocalFocusManager.current
    val platform = LocalTextToolbar.current
    var selecting by remember { mutableStateOf(false) }
    // The toolbar shows while something is selected, which the container does not otherwise tell.
    val toolbar = remember(platform) {
        object : TextToolbar {
            override val status get() = platform.status

            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?,
            ) {
                selecting = true
                platform.showMenu(rect, onCopyRequested, onPasteRequested, onCutRequested, onSelectAllRequested)
            }

            override fun hide() {
                selecting = false
                platform.hide()
            }
        }
    }
    CompositionLocalProvider(LocalTextToolbar provides toolbar) {
        SelectionContainer(modifier) {
            CompositionLocalProvider(LocalInSelection provides true, content = content)
        }
    }
    // Registered after the content's own handlers, so it is asked first.
    BackHandler(selecting) {
        focus.clearFocus()
        selecting = false
    }
}

/** A container whose own selection replaces the screen's, as a message bubble's does. */
@Composable
fun OwnSelection(modifier: Modifier = Modifier, content: @Composable () -> Unit) = SelectionContainer(modifier) {
    CompositionLocalProvider(LocalInSelection provides false, content = content)
}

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
    title = title?.let { { Selectable { it() } } },
    text = text?.let { { Selectable { it() } } },
)

/** A message from the app. It stays until dismissed, so that it can be read and copied. */
@Composable
fun NoticeBar(message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier.fillMaxWidth().padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = 4.dp,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
            TextButton(
                onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary),
            ) { Label("Dismiss") }
        }
    }
}
