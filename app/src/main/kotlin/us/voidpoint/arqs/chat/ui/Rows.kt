package us.voidpoint.arqs.chat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/*
 * The rows of every settings page: each row is a tile of its own, with small gaps and large outer corners.
 *
 * Adapted from the "Mosaic" style of Pumping Tracker, https://github.com/killermelon1458/pumping-tracker,
 * commit 135c74b, app/src/main/java/app/pumping/ui/foundation (Components.kt, Theme.kt, Adaptive.kt), which is
 * licensed under the Apache License 2.0. Changed: one style only, ARQS Chat's own colors, and Material 3 1.4.
 */

private val EDGE = 16.dp
private val OUTER = 24.dp
private val INNER = 6.dp

/** A settings page. Its rows are never wider than is comfortable to read. */
@Composable
fun SettingsPage(
    title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit,
) {
    Page(title, onBack, actions) { modifier ->
        Box(modifier.verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = EDGE).padding(top = 12.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp), content = content,
            )
        }
    }
}

class TileScope {
    internal val rows = mutableListOf<@Composable () -> Unit>()
    /** What a row remembers belongs to the page, as rows above it can come and go. */
    fun row(content: @Composable () -> Unit) { rows += content }
}

/** Whether the row is among what needs the user, which has a ground of its own. */
private val LocalUrgent = compositionLocalOf { false }

/** Rows that belong together. [urgent] is for what needs the user. */
@Composable
fun Tiles(heading: String? = null, note: String? = null, urgent: Boolean = false, content: TileScope.() -> Unit) {
    val rows = TileScope().apply(content).rows
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (heading != null) Text(
            heading, Modifier.padding(horizontal = EDGE).semantics { heading() },
            color = colors.primary, style = MaterialTheme.typography.titleSmall,
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            rows.forEachIndexed { index, row ->
                val top = if (index == 0) OUTER else INNER
                val bottom = if (index == rows.lastIndex) OUTER else INNER
                val shape = RoundedCornerShape(top, top, bottom, bottom)
                Surface(
                    Modifier.fillMaxWidth().clip(shape), shape,
                    color = if (urgent) colors.tertiaryContainer else colors.surfaceContainerHigh,
                    contentColor = if (urgent) colors.onTertiaryContainer else colors.onSurface,
                ) { CompositionLocalProvider(LocalUrgent provides urgent, content = row) }
            }
        }
        if (note != null) Box(Modifier.padding(horizontal = EDGE)) { Note(note) }
    }
}

/** An icon in a circle, in the one color of the theme, or in red for what destroys something. */
@Composable
fun RowIcon(icon: ImageVector, destroys: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tint = if (destroys) colors.error else if (LocalUrgent.current) colors.onTertiaryContainer else colors.primary
    Box(
        Modifier.size(40.dp).background(tint.copy(alpha = if (colors.surface.luminance() < .5f) .2f else .14f), CircleShape),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(22.dp), tint = tint) }
}

@Composable
private fun RowFrame(
    modifier: Modifier, leading: (@Composable () -> Unit)?, title: String, lines: List<String>,
    enabled: Boolean = true, titleColor: Color = Color.Unspecified, trailing: (@Composable () -> Unit)? = null,
) {
    val seen = if (enabled) Modifier else Modifier.alpha(.45f)
    Row(
        modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = EDGE, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            Box(seen) { leading() }
            Spacer(Modifier.width(14.dp))
        }
        Column(seen.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = titleColor, style = MaterialTheme.typography.bodyLarge)
            lines.forEach { Text(it, color = LocalContentColor.current.copy(alpha = .8f), style = MaterialTheme.typography.bodyMedium) }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

/** Left out where large text on a narrow phone needs the room: the words say the same. */
@Composable
private fun icon(icon: ImageVector?, destroys: Boolean = false): (@Composable () -> Unit)? {
    val roomy = LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale >= 180
    return if (icon == null || !roomy) null else { { RowIcon(icon, destroys) } }
}

/** Opens another page. */
@Composable
fun NavRow(
    title: String, vararg lines: String?, icon: ImageVector? = null, leading: (@Composable () -> Unit)? = icon(icon),
    opens: String = "Open", onClick: () -> Unit,
) = RowFrame(
    Modifier.clickable(onClickLabel = opens, role = Role.Button, onClick = onClick), leading, title, lines.filterNotNull(),
    trailing = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
)

/** Does something at once, or asks first. Red and a warning sign only for what [destroys] something. */
@Composable
fun ActionRow(
    title: String, vararg lines: String?, icon: ImageVector? = null, destroys: Boolean = false, enabled: Boolean = true,
    onClick: () -> Unit,
) = RowFrame(
    Modifier.clickable(enabled, role = Role.Button, onClick = onClick),
    icon(icon ?: Icons.Outlined.WarningAmber.takeIf { destroys }, destroys), title, lines.filterNotNull(), enabled,
    if (destroys) MaterialTheme.colorScheme.error else Color.Unspecified,
)

/** The mark in the switch says that it is on without needing the color. */
@Composable
fun SwitchTile(
    title: String, checked: Boolean, vararg lines: String?, icon: ImageVector? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit,
) = RowFrame(
    Modifier.toggleable(checked, enabled, Role.Switch, onValueChange = onChange), icon(icon), title, lines.filterNotNull(), enabled,
    trailing = {
        Switch(checked, null, enabled = enabled, thumbContent = if (!checked) null else {
            { Icon(Icons.Default.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
        })
    },
)

/** One of several choices. */
@Composable
fun ChoiceTile(label: String, chosen: Boolean, trailing: (@Composable () -> Unit)? = null, onChoose: () -> Unit) = RowFrame(
    Modifier.selectable(chosen, role = Role.RadioButton, onClick = onChoose), { RadioButton(chosen, null) }, label, emptyList(),
    trailing = trailing,
)

/** Something to read. [action] stands below it, such as copying it. */
@Composable
fun InfoRow(title: String, vararg lines: String?, icon: ImageVector? = null, leading: (@Composable () -> Unit)? = icon(icon), action: (@Composable () -> Unit)? = null) {
    Column {
        RowFrame(Modifier.semantics(mergeDescendants = true) {}, leading, title, lines.filterNotNull())
        if (action != null) Box(Modifier.padding(start = 4.dp, bottom = 4.dp).then(if (leading != null) Modifier.padding(start = 54.dp) else Modifier)) { action() }
    }
}

/** Fields and buttons. */
@Composable
fun ContentRow(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = EDGE, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

/** What is wrong is said in words and with a sign, as red is only for what destroys something. */
@Composable
fun SettingsField(
    label: String, value: String, problem: String?, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit,
) {
    val strong = MaterialTheme.colorScheme.onSurface
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), singleLine = true, label = { Label(label) }, isError = problem != null,
        supportingText = problem?.let { { Text(it) } }, keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        trailingIcon = if (problem == null) null else { { Icon(Icons.Outlined.WarningAmber, null) } },
        colors = OutlinedTextFieldDefaults.colors(
            errorBorderColor = strong, errorLabelColor = strong, errorSupportingTextColor = strong, errorTrailingIconColor = strong,
            errorCursorColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/** What Back does on a page with text to save: it asks before [unsaved] text is lost. */
@Composable
fun rememberLeave(model: AppViewModel, unsaved: Boolean, onDiscard: () -> Unit): () -> Unit {
    var ask by rememberSaveable { mutableStateOf(false) }
    BackHandler(unsaved) { ask = true }
    if (ask) Confirm(
        "Discard what you typed?", "It has not been saved.", "Discard", { onDiscard(); model.back() }, { ask = false }, dismiss = "Keep editing",
    )
    return { if (unsaved) ask = true else model.back() }
}
