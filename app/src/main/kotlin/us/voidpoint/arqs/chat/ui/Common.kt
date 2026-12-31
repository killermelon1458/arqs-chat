package us.voidpoint.arqs.chat.ui

import androidx.compose.material.icons.outlined.Timer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import us.voidpoint.arqs.chat.ui.logic.Countdown
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.compose.foundation.BorderStroke
import java.io.ByteArrayInputStream
import android.graphics.ImageDecoder
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import java.nio.ByteBuffer
import us.voidpoint.arqs.chat.contract.AvatarRef
import android.net.Uri
import android.os.PersistableBundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.ui.logic.LoadCache
import us.voidpoint.arqs.chat.ui.logic.initials

const val MAX_AVATAR_BYTES = 8_388_608

/** Scaffold with a back arrow. The title is a heading for screen readers. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(
    title: String,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                colors = barColors(),
                title = { Text(title, Modifier.semantics { heading() }) },
                navigationIcon = { if (onBack != null) BackButton(onBack) },
                actions = actions,
            )
        },
        bottomBar = bottomBar,
    ) { padding -> content(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) }
}

/** The same whether or not something has scrolled below it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun barColors() = MaterialTheme.colorScheme.surfaceContainerHigh.let { TopAppBarDefaults.topAppBarColors(it, it) }

@Composable
fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack, Modifier.size(48.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
}

/** In the bar of a chat. A gear, as it opens a page and not a menu. */
@Composable
fun SettingsButton(description: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp)) { Icon(Icons.Default.Settings, description) }
}

@Composable
fun Heading(text: String) {
    Text(text, Modifier.fillMaxWidth().semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

/** [title] and what is left of its time on one line, or below each other where that does not fit. */
@Composable
fun Timed(countdown: Countdown?, title: @Composable (Modifier) -> Unit) {
    if (countdown == null) return title(Modifier)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        title(Modifier.align(Alignment.CenterVertically).padding(end = 12.dp))
        CountdownText(countdown, Modifier.align(Alignment.CenterVertically))
    }
}

@Composable
fun TimedHeading(text: String, countdown: Countdown?) = Timed(countdown) {
    Text(text, it.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

/** In the last minute it also gets a clock, bold digits and a background of its own. */
@Composable
private fun CountdownText(countdown: Countdown, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    // Digits of equal width, so that nothing moves.
    val style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
    val spoken = modifier.testTag("countdown").clearAndSetSemantics { contentDescription = countdown.spoken }
    if (!countdown.urgent) return Text(countdown.text, spoken, color = colors.onSurfaceVariant, style = style)
    Row(
        spoken.background(colors.errorContainer, MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Timer, null, Modifier.size(with(LocalDensity.current) { 16.sp.toDp() }), tint = colors.onErrorContainer)
        Spacer(Modifier.width(4.dp))
        Text(countdown.text, color = colors.onErrorContainer, fontWeight = FontWeight.Bold, style = style)
    }
}

@Composable
fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun WideButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) { Label(text) }
}

@Composable
fun WideOutlinedButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val line = if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant
    OutlinedButton(
        onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled, border = BorderStroke(1.dp, line),
    ) { Label(text) }
}

/**
 * For the one box of a screen that is only for typing into it: the cursor is in it and the keyboard
 * shows when the screen opens, but not again when the user comes back to it.
 */
@Composable
fun rememberFirstFocus(): Modifier {
    val focus = remember { FocusRequester() }
    var opened by rememberSaveable { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        if (opened) return@LaunchedEffect
        // A dialog's window needs a frame before it can take the keyboard.
        withFrameNanos {}
        focus.requestFocus()
        keyboard?.show()
        opened = true
    }
    return Modifier.focusRequester(focus)
}

/** Decoded pictures shared by every place that shows one. A stored picture never changes under its reference. */
fun avatarCache(read: suspend (AvatarRef) -> ByteArray?) = LoadCache<AvatarRef, ImageBitmap>(16) { ref ->
    read(ref)?.let { bytes -> withContext(Dispatchers.Default) { previewBitmap(bytes)?.asImageBitmap() } }
}

/** Provided by the app root. */
val LocalAvatars = staticCompositionLocalOf { avatarCache { null } }

/**
 * The local picture when there is one, else initials, or empty space when [initialsFallback] is false.
 * Decorative, like [Initials].
 */
@Composable
fun Avatar(ref: AvatarRef?, name: String, size: Int = 40, initialsFallback: Boolean = true) {
    val cache = LocalAvatars.current
    val picture by key(cache, ref) {
        produceState(ref?.let(cache::peek)) { value = ref?.let { cache.get(it) } }
    }
    val shown = picture
    when {
        shown != null -> Image(shown, null, Modifier.size(size.dp).clip(CircleShape), contentScale = ContentScale.Crop)
        initialsFallback -> Initials(name, size)
        else -> Spacer(Modifier.size(size.dp))
    }
}

/** Decorative: the adjacent name is what gets read. */
@Composable
fun Initials(name: String, size: Int = 40) {
    Box(
        Modifier.size(size.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        // As large as the circle, not as the text around it, so that it is never cut off.
        val letters = with(LocalDensity.current) { (size * .4f).dp.toSp() }
        Text(
            initials(name), color = MaterialTheme.colorScheme.onSecondaryContainer,
            style = LocalTextStyle.current.copy(fontSize = letters, lineHeight = letters * 1.2f),
        )
    }
}

@Composable
fun Confirm(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String = "Cancel",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Label(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Label(dismiss) } },
    )
}

fun copyText(context: Context, label: String, text: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText(label, text)
    if (sensitive) {
        clip.description.extras = PersistableBundle().apply {
            // The literal value of ClipDescription.EXTRA_IS_SENSITIVE, which older releases ignore.
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

fun openNotificationSettings(context: Context) {
    val intent = if (android.os.Build.VERSION.SDK_INT >= 26) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    }
    context.startActivity(intent)
}

/** Reads at most [limit] bytes; null means the input was larger. */
fun InputStream.readBounded(limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toByteArray()
        if (out.size() + read > limit) return null
        out.write(buffer, 0, read)
    }
}

/** Sampled decode so that a large picture cannot exhaust memory in the preview. */
fun previewBitmap(bytes: ByteArray, maxSide: Int = 512): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
    // ImageDecoder applies the camera's rotation, which BitmapFactory ignores.
    if (Build.VERSION.SDK_INT >= 28) {
        return runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                decoder.setTargetSampleSize(sample)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }.getOrNull()
    }
    val bitmap = BitmapFactory.decodeByteArray(
        bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
    ) ?: return null
    return upright(bitmap, bytes)
}

/** Android 8 has only BitmapFactory, so the camera's rotation is applied here. */
private fun upright(bitmap: Bitmap, bytes: ByteArray): Bitmap {
    val orientation = runCatching {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
    }.getOrDefault(1)
    val matrix = Matrix()
    when (orientation) {
        2 -> matrix.postScale(-1f, 1f)
        3 -> matrix.postRotate(180f)
        4 -> matrix.postScale(1f, -1f)
        5 -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
        6 -> matrix.postRotate(90f)
        7 -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        8 -> matrix.postRotate(270f)
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

/** Opens the system photo picker and returns a bounded, decodable image. Nothing is sent anywhere. */
@Composable
fun rememberPicturePicker(onPicked: (AvatarInput, Bitmap) -> Unit, onProblem: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBounded(MAX_AVATAR_BYTES) } }
            }
            val data = bytes.getOrNull()
            val preview = data?.takeIf { it.isNotEmpty() }
                ?.let { withContext(Dispatchers.Default) { previewBitmap(it) } }
            when {
                bytes.isFailure -> onProblem("That picture could not be read.")
                data == null -> onProblem("That picture is larger than 8 MB.")
                preview == null -> onProblem("That picture format is not supported.")
                else -> onPicked(AvatarInput(data), preview)
            }
        }
    }
    return { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}
