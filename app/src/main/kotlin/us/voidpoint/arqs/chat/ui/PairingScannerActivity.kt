package us.voidpoint.arqs.chat.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import com.google.zxing.ResultPoint
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.Size
import com.journeyapps.barcodescanner.camera.CenterCropStrategy
import us.voidpoint.arqs.chat.ui.logic.PairingCodeReader

/**
 * Adapted from Pumping Tracker. ZXing owns the camera permission and preview rotation. It reads until
 * the whole pairing was seen, in one code or in several. When nothing is read for a while it suggests the
 * series of smaller codes, and then a file.
 */
class PairingScannerActivity : CaptureActivity() {
    private lateinit var scanner: DecoratedBarcodeView
    private val reader = PairingCodeReader()
    private lateinit var file: Button

    override fun initializeContent(): DecoratedBarcodeView = super.initializeContent().also { scanner = it }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // CaptureManager builds its camera settings inside onCreate; apply ours before the camera opens.
        scanner.cameraSettings = scanner.cameraSettings.apply {
            isAutoFocusEnabled = true
            isContinuousFocusEnabled = true
            isMeteringEnabled = true
        }
        scanner.barcodeView.marginFraction = 0.07
        scanner.barcodeView.previewScalingStrategy = SharpPreview()
        // Replaces CaptureManager's callback, which would end at the first code.
        scanner.decodeContinuous(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult) {
                val before = reader.read
                val text = reader.add(result.text ?: return)
                if (text == null) {
                    if (reader.read != before) waitForMore()
                    if (reader.expected > 1) scanner.setStatusText("${reader.read} of ${reader.expected} codes read. Hold still.")
                    return
                }
                scanner.pause()
                setResult(Activity.RESULT_OK, Intent(Intents.Scan.ACTION).putExtra(Intents.Scan.RESULT, text))
                finish()
            }

            override fun possibleResultPoints(points: MutableList<ResultPoint>) = Unit
        })
        file = Button(this).apply {
            text = "Not working? Use a file"
            visibility = Button.INVISIBLE
            setOnClickListener {
                setResult(Activity.RESULT_CANCELED, Intent().putExtra(USE_FILE, true))
                finish()
            }
        }
        val place = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        )
        place.topMargin = (48 * resources.displayMetrics.density).toInt()
        addContentView(file, place)
        waitForMore()
    }

    private val suggestSeries = Runnable { if (reader.read == 0) scanner.setStatusText(SERIES_HINT) }
    private val suggestFile = Runnable { file.visibility = Button.VISIBLE }

    /** Starts the time without a new code afresh. */
    private fun waitForMore() {
        file.removeCallbacks(suggestSeries)
        file.removeCallbacks(suggestFile)
        file.postDelayed(suggestSeries, SERIES_AFTER_MS)
        file.postDelayed(suggestFile, FILE_AFTER_MS)
    }

    override fun onDestroy() {
        file.removeCallbacks(suggestSeries)
        file.removeCallbacks(suggestFile)
        super.onDestroy()
    }

    companion object {
        const val USE_FILE = "us.voidpoint.arqs.chat.USE_FILE"
        private const val SERIES_AFTER_MS = 8_000L
        private const val FILE_AFTER_MS = 20_000L
        const val SERIES_HINT = "Not scanning? On the other phone, tap \u201CQR code won\u2019t scan?\u201D below the code."
    }
}

/** Prefers a preview of at least 1080p, also on a screen with fewer pixels: more of them for each module. */
private class SharpPreview : CenterCropStrategy() {
    override fun getScore(size: Size, desired: Size): Float =
        super.getScore(size, desired) * minOf(1f, size.width * size.height / (1920f * 1080f))
}
