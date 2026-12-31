package us.voidpoint.arqs.chat.svg

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import android.util.Xml
import com.caverock.androidsvg.RenderOptions
import com.caverock.androidsvg.SVG
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt
import org.xmlpull.v1.XmlPullParser

/** What is wanted of a drawing: all of it, its longer side [maxSide] pixels, or one part of it. */
data class SvgAsk(val maxSide: Int, val part: SvgPart? = null)

/** The part from [left], [top] to [right], [bottom], each from 0 to 1 of the whole, on [width] by [height] pixels. */
data class SvgPart(
    val left: Float, val top: Float, val right: Float, val bottom: Float, val width: Int, val height: Int,
)

/**
 * Draws an SVG file that may have been made to do harm. It runs in [SvgService]'s own process, where
 * neither running out of memory nor a crash reaches the app, and which ends when it takes too long.
 */
object SvgDrawing {
    const val MAX_BYTES = 4 * 1024 * 1024
    const val MAX_SIDE = 4096
    const val MAX_ELEMENTS = 50_000
    const val MAX_DEPTH = 100
    private const val MAX_RATIO = 40f
    /** Pixels of all pictures inside a drawing together. */
    private const val MAX_PICTURES = 25_000_000L
    /** Bytes of the layers that see-through groups and masks need at the same time. */
    private const val MAX_LAYERS = 160_000_000L
    /** Shown behind see-through parts, in the dark theme too: most drawings are made for paper. */
    private const val PAPER = 0xFFF2F2F2.toInt()

    /** Null when it cannot be drawn or is refused. Needs a thread with a large stack. */
    fun draw(bytes: ByteArray, ask: SvgAsk): Bitmap? = try {
        if (bytes.size > MAX_BYTES || !allowed(bytes)) null else drawAllowed(bytes, ask)
    } catch (_: Throwable) {
        null // includes running out of memory or stack
    }

    private fun drawAllowed(bytes: ByteArray, ask: SvgAsk): Bitmap? {
        SVG.setInternalEntitiesEnabled(false)
        // Without a file resolver the library cannot ask for anything outside the drawing.
        SVG.deregisterExternalFileResolver()
        val svg = SVG.getFromInputStream(ByteArrayInputStream(bytes))
        var width = svg.documentWidth
        var height = svg.documentHeight
        val box = svg.documentViewBox
        if (!(width > 0 && height > 0)) {
            // As browsers do for a drawing that does not say its size.
            width = box?.width() ?: 300f
            height = box?.height() ?: 150f
        }
        val ratio = width / height
        if (!(width > 0 && height > 0 && ratio >= 1 / MAX_RATIO && ratio <= MAX_RATIO)) return null
        if (box == null) svg.setDocumentViewBox(0f, 0f, width, height)
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        val part = ask.part
        return if (part == null) {
            val side = ask.maxSide.coerceIn(1, MAX_SIDE)
            val wide = if (ratio >= 1) side else (side * ratio).roundToInt().coerceAtLeast(1)
            val high = if (ratio >= 1) (side / ratio).roundToInt().coerceAtLeast(1) else side
            paint(svg, wide, high, wide.toFloat(), high.toFloat(), 0f, 0f)
        } else {
            if (part.width !in 1..MAX_SIDE || part.height !in 1..MAX_SIDE) return null
            val wholeWidth = part.width / (part.right - part.left)
            val wholeHeight = part.height / (part.bottom - part.top)
            if (!(wholeWidth > 0 && wholeHeight > 0 && wholeWidth.isFinite() && wholeHeight.isFinite())) return null
            paint(svg, part.width, part.height, wholeWidth, wholeHeight, part.left * wholeWidth, part.top * wholeHeight)
        }
    }

    private fun paint(
        svg: SVG, width: Int, height: Int, wholeWidth: Float, wholeHeight: Float, left: Float, top: Float,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = LayerLimit(bitmap)
        canvas.drawColor(PAPER)
        canvas.translate(-left, -top)
        svg.renderToCanvas(canvas, RenderOptions.create().viewPort(0f, 0f, wholeWidth, wholeHeight))
        return bitmap
    }

    /** Each layer is a picture as large as the canvas, and layers can be inside each other. */
    private class LayerLimit(bitmap: Bitmap) : Canvas(bitmap) {
        private val most = (MAX_LAYERS / (bitmap.width.toLong() * bitmap.height * 4)).toInt().coerceIn(4, 40)
        private val layers = ArrayDeque<Int>()

        private fun count(layer: Int): Int {
            while (layers.isNotEmpty() && layers.last() >= layer) layers.removeLast()
            layers.addLast(layer)
            check(layers.size <= most) { "too many layers" }
            return layer
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun saveLayer(bounds: RectF?, paint: Paint?, saveFlags: Int) =
            count(super.saveLayer(bounds, paint, saveFlags))

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun saveLayerAlpha(bounds: RectF?, alpha: Int, saveFlags: Int) =
            count(super.saveLayerAlpha(bounds, alpha, saveFlags))
    }

    /** Reads the file through once before the library does: size, nesting, and nothing from outside. */
    private fun allowed(bytes: ByteArray): Boolean {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(bytes), null)
        var elements = 0
        var pictures = 0L
        // The text of the style element being read, put together as the library does.
        var style: StringBuilder? = null
        while (true) when (parser.nextToken()) {
            XmlPullParser.END_DOCUMENT -> return elements > 0
            XmlPullParser.DOCDECL -> if (parser.text.orEmpty().contains("<!ENTITY")) return false
            XmlPullParser.PROCESSING_INSTRUCTION ->
                if (parser.text.orEmpty().trimStart().startsWith("xml-stylesheet")) return false
            XmlPullParser.START_TAG -> {
                if (++elements > MAX_ELEMENTS || parser.depth > MAX_DEPTH) return false
                if (elements == 1 && parser.name != "svg") return false
                if (style != null) return false
                if (parser.name == "style") style = StringBuilder()
                for (index in 0 until parser.attributeCount) {
                    val value = parser.getAttributeValue(index)
                    if (reachesOutside(value)) return false
                    if (parser.getAttributeName(index) != "href") continue
                    val target = value.trim()
                    if (target.startsWith("data:")) {
                        pictures += picturePixels(target)
                        if (pictures > MAX_PICTURES) return false
                    } else if (target.isNotEmpty() && !target.startsWith("#")) return false
                }
            }
            XmlPullParser.END_TAG -> {
                if (style != null && reachesOutside(style.toString())) return false
                style = null
            }
            XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> style?.append(parser.text.orEmpty())
        }
    }

    private val OUTSIDE = Regex("""@import|url\(\s*["']?\s*(?!["'\s]|#|data:)""", RegexOption.IGNORE_CASE)

    private fun reachesOutside(css: String) = OUTSIDE.containsMatchIn(css)

    private fun picturePixels(data: String): Long {
        val comma = data.indexOf(',')
        if (comma < 0) return 0
        val picture = Base64.decode(data.substring(comma + 1), Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(picture, 0, picture.size, bounds)
        return bounds.outWidth.coerceAtLeast(0).toLong() * bounds.outHeight.coerceAtLeast(0)
    }
}
