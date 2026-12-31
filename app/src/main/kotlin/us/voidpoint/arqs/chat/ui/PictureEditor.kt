package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.PicturePart
import us.voidpoint.arqs.chat.ui.logic.*

/** What a gesture or a button does to the part as it is by then: several can come before the next frame is drawn. */
internal typealias Move = (PicturePart) -> PicturePart

/** How far one press of an arrow moves the picture, in sides of the frame. */
private const val STEP = .1f

/** Lets a page choose a picture for [target], shown as [name]. The editor takes its place meanwhile, and what was typed there stays. */
@Composable
fun WithPictureEditor(model: AppViewModel, target: String, name: String, page: @Composable (pick: () -> Unit) -> Unit) {
    val context = LocalContext.current.applicationContext
    val desk = model.pictures
    // The system's own picker. Nothing is sent anywhere.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) desk.pick(context, uri, target)
    }
    val holder = rememberSaveableStateHolder()
    val draft = desk.open?.takeIf { it.target == target }
    when {
        draft != null -> PictureEditor(draft, name, desk.busy != null, desk::move, { desk.cancel(context) }) { desk.use(context) }
        desk.busy == target -> {
            BackHandler { desk.cancel(context) }
            Page("Move and zoom", { desk.cancel(context) }) {
                Column(it.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Opening the picture…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        else -> holder.SaveableStateProvider("page") {
            page { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        }
    }
}

/** The picture under a round frame. It always fills the frame. */
@Composable
fun PictureEditor(
    draft: PictureDraft, name: String, saving: Boolean, onMove: (Move) -> Unit, onCancel: () -> Unit, onUse: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val load by produceState<Result<Bitmap?>?>(null, draft.file) {
        value = Result.success(withContext(Dispatchers.IO) { PictureFiles(context).open(draft.file) })
    }
    val picture = remember(load) { load?.getOrNull()?.asImageBitmap() }
    val leave = { if (!saving) onCancel() }
    BackHandler(onBack = leave)
    Page("Move and zoom", leave) { modifier ->
        BoxWithConstraints(modifier) {
            val frame = @Composable { place: Modifier ->
                when {
                    picture != null -> Frame(picture, draft.part, place, onMove)
                    load != null -> Box(place.padding(20.dp)) { Text("The picture is no longer there. Choose it again.") }
                    else -> Box(place, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
            }
            val controls = @Composable { place: Modifier, fill: Boolean ->
                Controls(picture, draft.part, name, saving, place, fill, onMove, leave, onUse)
            }
            val half = maxWidth * .5f
            val most = maxHeight * .6f
            if (maxWidth > maxHeight) Row {
                frame(Modifier.weight(1f).fillMaxHeight())
                controls(Modifier.width(minOf(360.dp, half)).fillMaxHeight(), true)
            } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                frame(Modifier.weight(1f).fillMaxWidth())
                controls(Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = most), false)
            }
        }
    }
}

@Composable
private fun Frame(picture: ImageBitmap, part: PicturePart, modifier: Modifier, onMove: (Move) -> Unit) {
    val move by rememberUpdatedState(onMove)
    val colors = MaterialTheme.colorScheme
    Canvas(
        modifier.clipToBounds().testTag("frame")
            .semantics {
                contentDescription = "Your picture in a round frame. Drag to move it, and use two fingers to zoom. The buttons do the same."
                stateDescription = part.spoken()
                liveRegion = LiveRegionMode.Polite
            }
            .pointerInput(picture) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val side = frameSide(size.width.toFloat(), size.height.toFloat())
                    // Where the fingers were before this movement.
                    val from = centroid - Offset(size.width / 2f, size.height / 2f)
                    move { it.moved(picture.width, picture.height, pan.x / side, pan.y / side, zoom, from.x / side, from.y / side) }
                }
            },
    ) {
        val side = frameSide(size.width, size.height)
        val round = Rect(center - Offset(side / 2, side / 2), androidx.compose.ui.geometry.Size(side, side))
        drawPart(picture, part, round)
        val circle = Path().apply { addOval(round) }
        clipPath(circle, ClipOp.Difference) { drawRect(colors.surface.copy(alpha = .72f)) }
        drawPath(circle, colors.onSurface, style = Stroke(2.dp.toPx()))
    }
}

private fun androidx.compose.ui.unit.Density.frameSide(width: Float, height: Float) =
    (minOf(width, height) - 32.dp.toPx()).coerceAtLeast(48.dp.toPx())

/** Draws the picture so that [part] fills [frame]. The rest of it lies around. */
private fun DrawScope.drawPart(picture: ImageBitmap, part: PicturePart, frame: Rect) {
    val scale = frame.width / part.side(picture.width, picture.height)
    drawImage(
        picture,
        dstOffset = IntOffset(
            (frame.center.x - part.x * picture.width * scale).roundToInt(), (frame.center.y - part.y * picture.height * scale).roundToInt(),
        ),
        dstSize = IntSize((picture.width * scale).roundToInt(), (picture.height * scale).roundToInt()),
        filterQuality = FilterQuality.Medium,
    )
}

@Composable
private fun Controls(
    picture: ImageBitmap?, part: PicturePart, name: String, saving: Boolean, modifier: Modifier, fill: Boolean,
    onMove: (Move) -> Unit, onCancel: () -> Unit, onUse: () -> Unit,
) {
    val ready = picture != null && !saving
    Column(modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        Column(
            Modifier.weight(1f, fill).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (picture != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(40.dp).clip(CircleShape).testTag("sample")) {
                    drawPart(picture, part, Rect(Offset.Zero, size))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(name.ifBlank { "Your name" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Note("This is how it looks in the chat list.")
                }
            }
            Text("Zoom", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge)
            Slider(
                part.zoom, { zoom -> picture?.let { onMove { now -> now.moved(it.width, it.height, 0f, 0f, zoom / now.zoom) } } },
                Modifier.semantics {
                    contentDescription = "Zoom"
                    stateDescription = "%.1f times".format(java.util.Locale.US, part.zoom)
                },
                enabled = ready, valueRange = 1f..MOST_ZOOM,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Mover("Move picture left", Icons.AutoMirrored.Filled.KeyboardArrowLeft, picture, part, -STEP, 0f, ready, onMove)
                Mover("Move picture right", Icons.AutoMirrored.Filled.KeyboardArrowRight, picture, part, STEP, 0f, ready, onMove)
                Mover("Move picture up", Icons.Default.KeyboardArrowUp, picture, part, 0f, -STEP, ready, onMove)
                Mover("Move picture down", Icons.Default.KeyboardArrowDown, picture, part, 0f, STEP, ready, onMove)
            }
        }
        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) { WideOutlinedButton("Cancel", enabled = !saving, onClick = onCancel) }
            Box(Modifier.weight(1f)) { WideButton("Use", enabled = ready, onClick = onUse) }
        }
    }
}

/** Off where the picture ends, as it always fills the frame. */
@Composable
private fun Mover(
    label: String, icon: ImageVector, picture: ImageBitmap?, part: PicturePart, dx: Float, dy: Float, ready: Boolean, onMove: (Move) -> Unit,
) {
    val move: Move = { now -> picture?.let { now.moved(it.width, it.height, dx, dy) } ?: now }
    FilledTonalIconButton({ onMove(move) }, Modifier.size(48.dp), enabled = ready && move(part) != part) { Icon(icon, label) }
}
