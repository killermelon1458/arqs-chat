package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.graphics.Paint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.PaintCompat
import androidx.emoji2.emojipicker.EmojiPickerView
import androidx.emoji2.text.EmojiCompat
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.core.ports.isSingleEmoji
import us.voidpoint.arqs.chat.core.ports.plainEmoji

/** Offered in every menu; every supported Android version draws them. */
val COMMON_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢")

/** How far a reaction reaches over the bubble: no more than the space below the bubble's text. */
private val OVERLAP = 6.dp
private val BADGE = 24.dp
val REACTION_ROW = 48.dp

/** The emoji picked last that is not one of the common ones. On this device only. */
class LastEmoji(context: Context) {
    private val prefs = context.getSharedPreferences("arqs-chat-reactions", Context.MODE_PRIVATE)
    var value: String?
        get() = prefs.getString("last", null)?.takeIf { isSingleEmoji(it) && canDraw(it) }
        set(value) = prefs.edit().putString("last", value).apply()

    fun used(emoji: String) {
        if (COMMON_REACTIONS.none { same(it, emoji) }) value = emoji
    }
}

private fun same(one: String?, other: String?) =
    if (one == null || other == null) one == other else plainEmoji(one) == plainEmoji(other)

/** False where this phone would show an empty box, or the parts of a joined emoji one by one. */
fun canDraw(emoji: String): Boolean = PaintCompat.hasGlyph(Paint(), emoji) || runCatching {
    EmojiCompat.isConfigured() && EmojiCompat.get().loadState == EmojiCompat.LOAD_STATE_SUCCEEDED &&
        EmojiCompat.get().getEmojiMatch(emoji, Int.MAX_VALUE) == EmojiCompat.EMOJI_SUPPORTED
}.getOrDefault(false)

/** [emoji] at a size that does not follow the text size, as its place does not grow with it. */
@Composable
private fun Emoji(emoji: String, size: Dp, modifier: Modifier = Modifier) {
    val drawn = remember(emoji) { canDraw(emoji) }
    if (drawn) Text(emoji, modifier, style = TextStyle(fontSize = with(LocalDensity.current) { size.toSp() }), maxLines = 1)
    else Icon(Icons.Default.EmojiEmotions, "An emoji this phone cannot show", modifier.size(size))
}

/**
 * The emoji above a message's menu, or null where the chat has none. Call the result with the message
 * and what closes the menu. Picking the current reaction again removes it.
 */
@Composable
fun rememberReactionRow(
    model: AppViewModel, conversation: ConversationId, offered: Boolean,
): (Message, () -> Unit) -> (@Composable () -> Unit)? {
    val context = LocalContext.current
    val last = remember(context) { LastEmoji(context) }
    var picking by remember { mutableStateOf<Message?>(null) }
    fun react(message: Message, emoji: String) {
        last.used(emoji)
        val own = message.reactions.find { it.own }?.emoji
        model.submit(Command.React(conversation, message.id, message.order, emoji.takeIf { !same(own, it) }))
    }
    picking?.let { message -> EmojiPicker({ picking = null; react(message, it) }) { picking = null } }
    return { message, close ->
        if (!offered) null else {
            {
                ReactionRow(
                    message.reactions.find { it.own }?.emoji, last.value, { close(); react(message, it) },
                ) { close(); picking = message }
            }
        }
    }
}

@Composable
fun ReactionRow(own: String?, last: String?, onPick: (String) -> Unit, onMore: () -> Unit) {
    Surface(shape = CircleShape, tonalElevation = 3.dp, shadowElevation = 3.dp) {
        Row(Modifier.height(REACTION_ROW).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
            // An own reaction that is neither common nor the last one is there too, to be taken back.
            val choices = COMMON_REACTIONS + listOfNotNull(last, own).fold(emptyList()) { rest, emoji ->
                if ((COMMON_REACTIONS + rest).any { same(it, emoji) }) rest else rest + emoji
            }
            choices.forEach { emoji ->
                val chosen = same(own, emoji)
                Box(
                    Modifier.size(44.dp, REACTION_ROW).padding(vertical = 4.dp).clip(CircleShape)
                        .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .clickable(onClickLabel = if (chosen) "Remove your reaction" else "React") { onPick(emoji) }
                        .semantics { selected = chosen },
                    contentAlignment = Alignment.Center,
                ) { Emoji(emoji, 24.dp) }
            }
            IconButton(onMore, Modifier.size(44.dp, REACTION_ROW)) { Icon(Icons.Default.Add, "More emoji") }
        }
    }
}

/** All emoji this phone can draw, from Android's own picker library. Works offline. */
@Composable
private fun EmojiPicker(onPick: (String) -> Unit, onClose: () -> Unit) {
    val pick by rememberUpdatedState(onPick)
    Window(onClose, DialogProperties()) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 3.dp) {
            Column {
                AndroidView(
                    { context ->
                        EmojiPickerView(context).apply {
                            emojiGridColumns = 8
                            setOnEmojiPickedListener { if (isSingleEmoji(it.emoji)) pick(it.emoji) }
                        }
                    },
                    Modifier.fillMaxWidth().height(380.dp),
                )
                TextButton(onClose, Modifier.align(Alignment.End).padding(horizontal = 8.dp)) { Label("Cancel") }
            }
        }
    }
}

/** Equal emoji counted together, the most frequent first. */
fun countReactions(reactions: List<Reaction>): List<Pair<String, Int>> =
    reactions.groupBy { plainEmoji(it.emoji) }.values.map { it.first().emoji to it.size }.sortedByDescending { it.second }

/**
 * [bubble] with its reactions on the bottom corner that faces the middle of the screen. They reach a
 * little over the bubble and have their own space below it, so they cover neither text nor time.
 */
@Composable
fun WithReactions(
    message: Message, onRemove: () -> Unit, modifier: Modifier = Modifier, bubble: @Composable () -> Unit,
) {
    if (message.reactions.isEmpty()) return Box(modifier) { bubble() }
    var open by remember { mutableStateOf(false) }
    val outgoing = message.direction == Direction.Outgoing
    Layout(
        {
            bubble()
            // Not part of a text selection of the chat.
            DisableSelection { ReactionBadge(message.reactions) { open = true } }
        },
        modifier,
    ) { (body, badge), constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val main = body.measure(free)
        val mark = badge.measure(free)
        val width = maxOf(main.width, mark.width)
        val top = main.height - OVERLAP.roundToPx()
        layout(width, top + mark.height) {
            main.place(if (outgoing) width - main.width else 0, 0)
            mark.place(if (outgoing) 0 else width - mark.width, top)
        }
    }
    if (open) ReactionsDialog(message.reactions, { open = false; onRemove() }) { open = false }
}

/** What [WithReactions] adds below a bubble. */
val REACTION_OVERHANG = BADGE - OVERLAP

private const val KINDS = 5

@Composable
private fun ReactionBadge(reactions: List<Reaction>, onOpen: () -> Unit) {
    val counted = countReactions(reactions)
    val description = "Reactions: " + counted.joinToString { (emoji, count) -> if (count > 1) "$emoji $count" else emoji }
    Surface(
        shape = CircleShape,
        color = if (reactions.any { it.own }) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.surface),
    ) {
        Row(
            Modifier.clickable(onClickLabel = "Show who reacted", onClick = onOpen)
                .clearAndSetSemantics { contentDescription = description; onClick("Show who reacted") { onOpen(); true } }
                .height(BADGE).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            counted.take(KINDS).forEach { (emoji, count) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Emoji(emoji, 13.dp)
                    if (count > 1) Text(" $count", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
            if (counted.size > KINDS) Text("…", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ReactionsDialog(reactions: List<Reaction>, onRemove: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Reactions") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                reactions.forEach {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Emoji(it.emoji, 24.dp)
                        Text(it.by)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Label("Close") } },
        dismissButton = {
            if (reactions.any { it.own }) TextButton(onRemove) { Label("Remove yours") }
        },
    )
}
