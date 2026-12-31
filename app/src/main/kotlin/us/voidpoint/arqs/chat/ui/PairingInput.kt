package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.PairingSource

/** Dark on white with a quiet zone in every theme. Null when the data does not fit; never truncated. */
fun pairingQr(
    text: String, size: Int = 1024, level: ErrorCorrectionLevel = ErrorCorrectionLevel.L, mask: Int? = null,
): Bitmap? = runCatching {
    // Naming a character set would only make the code of plain characters larger.
    val hints = buildMap<EncodeHintType, Any> {
        put(EncodeHintType.ERROR_CORRECTION, level)
        put(EncodeHintType.MARGIN, 4)
        mask?.let { put(EncodeHintType.QR_MASK_PATTERN, it) }
    }
    val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix.get(index % matrix.width, index / matrix.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
    Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
}.getOrNull()

/**
 * The pictures to show in turn: every code twice, drawn differently. About one code in a hundred has a
 * pattern that the scanner takes for a corner mark, and it would never be read; both drawings hardly ever do.
 */
fun pairingImages(codes: List<String>): List<Bitmap?> =
    listOf(ErrorCorrectionLevel.M, ErrorCorrectionLevel.L).flatMap { level -> codes.map { pairingQr(it, level = level) } }

/**
 * One code that stands alone on the screen. The same data can be drawn in eight ways, and now and then the
 * scanner cannot take one of them, so each is read back first and the first that works is used.
 */
fun singlePairingImage(code: String): Bitmap? =
    (listOf<Int?>(null) + (0..7)).asSequence().mapNotNull { pairingQr(code, mask = it) }.firstOrNull { reads(it, code) }
        ?: pairingQr(code)

/** Whether the scanner's own reader takes [image], as large as it is drawn and as small as a camera may see it. */
internal fun reads(image: Bitmap, code: String): Boolean = listOf(1024, 420, 330).all { side ->
    val seen = if (side == image.width) image else Bitmap.createScaledBitmap(image, side, side, true)
    val pixels = IntArray(side * side)
    seen.getPixels(pixels, 0, side, 0, 0, side, side)
    val source = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))
    runCatching { MultiFormatReader().decode(source).text }.getOrNull() == code
}

class PairingInput(val scan: () -> Unit, val paste: () -> Unit, val file: () -> Unit)

/** Camera, pasted text and file input. A cancelled scan or picker makes no engine call. */
@Composable
fun rememberPairingInput(model: AppViewModel): PairingInput {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Deliberately not saveable: pasted pairing data never enters saved instance state.
    var pasting by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBounded(AppViewModel.MAX_ARTIFACT_BYTES) }
                }
            }
            val bytes = read.getOrNull()?.let { it.toString(Charsets.UTF_8).trim().toByteArray(Charsets.UTF_8) }
            if (bytes == null) model.message = "That file could not be read or is too large."
            else model.import(bytes, PairingSource.File)
        }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) model.import(text.toByteArray(Charsets.UTF_8), PairingSource.Camera)
        else if (result.originalIntent?.getBooleanExtra(PairingScannerActivity.USE_FILE, false) == true) {
            model.message = "Ask the other person to tap Save as file and send you the file, then choose it here."
            picker.launch(arrayOf("*/*"))
        }
    }
    if (pasting) {
        AlertDialog(
            onDismissRequest = { pasting = false; pasted = "" },
            title = { Text("Paste pairing data") },
            text = {
                OutlinedTextField(
                    pasted, { pasted = it.take(AppViewModel.MAX_ARTIFACT_BYTES) }, rememberFirstFocus(), maxLines = 6,
                    label = { Label("Pairing data") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        // Messaging apps may wrap the text; pairing data never contains spaces.
                        val value = pasted.filterNot { it.isWhitespace() }
                        pasting = false
                        pasted = ""
                        model.import(value.toByteArray(Charsets.UTF_8), PairingSource.Paste)
                    },
                    enabled = pasted.isNotBlank(),
                ) { Label("Review") }
            },
            dismissButton = { TextButton(onClick = { pasting = false; pasted = "" }) { Label("Cancel") } },
        )
    }
    return PairingInput(
        scan = {
            scanner.launch(
                ScanOptions().setCaptureActivity(PairingScannerActivity::class.java)
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE).setOrientationLocked(false).setBeepEnabled(false)
                    .setPrompt("Hold the camera on the ARQS Chat pairing code"),
            )
        },
        paste = { pasting = true },
        file = { picker.launch(arrayOf("*/*")) },
    )
}
