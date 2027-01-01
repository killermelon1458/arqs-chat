package us.voidpoint.arqs.chat.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import kotlin.math.hypot
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.MainActivity
import us.voidpoint.arqs.chat.svg.SvgAsk
import us.voidpoint.arqs.chat.svg.SvgDrawing
import us.voidpoint.arqs.chat.svg.SvgPart
import us.voidpoint.arqs.chat.ui.logic.Part

/** Real fingers on a real screen: a red mark in a made-up picture stays where it was between them. */
class ZoomDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private class Shown(val kind: String, val whole: ImageBitmap, val pixels: IntSize?, val sharpen: suspend (SvgPart) -> ImageBitmap?)

    private data class Spot(val x: Float, val y: Float, val left: Int, val top: Int)

    /** The middle and the corner of all points of one color. */
    private fun spot(red: Boolean): Spot? {
        val screen = instrumentation.uiAutomation.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false)
        val all = IntArray(screen.width * screen.height).also { screen.getPixels(it, 0, screen.width, 0, 0, screen.width, screen.height) }
        var x = 0L; var y = 0L; var n = 0; var left = Int.MAX_VALUE; var top = Int.MAX_VALUE
        for (i in all.indices) {
            val r = all[i] shr 16 and 255; val g = all[i] shr 8 and 255; val b = all[i] and 255
            if (if (red) r > 110 && g < r / 2 && b < r / 2 else b > 110 && r < b / 2 && g < b / 2) {
                n++; x += i % screen.width; y += i / screen.width; left = minOf(left, i % screen.width); top = minOf(top, i / screen.width)
            }
        }
        if (n < 9) {
            val middle = all[all.size / 2 + screen.width / 2]
            val focus = android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys window windows"))
                .use { String(it.readBytes()) }.lineSequence().firstOrNull { "mCurrentFocus" in it }?.trim()
            tell("nothing found on ${screen.width}x${screen.height}, in the middle ${Integer.toHexString(middle)}, $focus")
        }
        return if (n < 9) null else Spot(x.toFloat() / n, y.toFloat() / n, left, top)
    }

    private fun send(start: Long, action: Int, vararg at: Pair<Float, Float>) {
        val ids = Array(at.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val places = Array(at.size) { MotionEvent.PointerCoords().apply { x = at[it].first; y = at[it].second; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at.size, ids, places, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        instrumentation.uiAutomation.injectInputEvent(event, true)
        event.recycle()
        SystemClock.sleep(12)
    }

    private fun tell(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString("lab", line) })

    private val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT

    /** Two fingers go from [from] to [to] pixels apart; then their middle moves by [dx] and [dy]. [held] is asked before they are lifted. */
    private fun <T> pinch(x: Float, y: Float, from: Float, to: Float, dx: Float, dy: Float, held: () -> T): T {
        val start = SystemClock.uptimeMillis()
        fun pair(mx: Float, my: Float, apart: Float) = arrayOf(mx - apart / 2 to my, mx + apart / 2 to my)
        send(start, MotionEvent.ACTION_DOWN, pair(x, y, from)[0])
        send(start, MotionEvent.ACTION_POINTER_DOWN or second, *pair(x, y, from))
        for (i in 1..25) send(start, MotionEvent.ACTION_MOVE, *pair(x, y, from + (to - from) * i / 25))
        for (i in 1..15) send(start, MotionEvent.ACTION_MOVE, *pair(x + dx * i / 15, y + dy * i / 15, to))
        // Android shows moving fingers a little ahead of where they are, so they rest before anything is measured.
        repeat(5) { send(start, MotionEvent.ACTION_MOVE, *pair(x + dx, y + dy, to)) }
        SystemClock.sleep(60)
        val result = held()
        // One after the other, as fingers do.
        send(start, MotionEvent.ACTION_POINTER_UP or second, *pair(x + dx, y + dy, to))
        send(start, MotionEvent.ACTION_UP, pair(x + dx, y + dy, to)[0])
        return result
    }

    private fun drag(x: Float, y: Float, dx: Float, dy: Float) {
        val start = SystemClock.uptimeMillis()
        send(start, MotionEvent.ACTION_DOWN, x to y)
        for (i in 1..15) send(start, MotionEvent.ACTION_MOVE, x + dx * i / 15 to y + dy * i / 15)
        send(start, MotionEvent.ACTION_UP, x + dx to y + dy)
    }

    private fun doubleTap(x: Float, y: Float) = repeat(2) {
        val start = SystemClock.uptimeMillis()
        send(start, MotionEvent.ACTION_DOWN, x to y); send(start, MotionEvent.ACTION_UP, x to y)
        SystemClock.sleep(80)
    }

    private fun parts(kind: String, parts: PictureParts) = Shown(kind, parts.whole(2048)!!.asImageBitmap(), IntSize(parts.size.width, parts.size.height)) {
        parts.part(Part(it.left, it.top, it.right, it.bottom), it.width, it.height)?.asImageBitmap()
    }

    @Test fun aMarkStaysBetweenTheFingers() {
        val folder = File(context.cacheDir, "zoom-test").apply { deleteRecursively(); mkdirs() }
        val picture = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888)
        Canvas(picture).apply {
            drawColor(Color.rgb(90, 110, 90))
            drawRect(2580f, 1180f, 2620f, 1220f, Paint().apply { color = Color.RED })
            drawRect(0f, 0f, 60f, 60f, Paint().apply { color = Color.BLUE })
        }
        val file = File(folder, "marks.jpg").apply { outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
        picture.recycle()
        val drawing = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 4000 3000"><rect width="4000" height="3000" fill="#5a6e5a"/>
            <rect x="2580" y="1180" width="40" height="40" fill="#f00"/><rect width="60" height="60" fill="#00f"/></svg>""".toByteArray()
        LargePicture.prepare(file, folder, { true }) {}
        val photo = PhotoFile.of(file)!!
        val large = LargePicture.open(file, folder)!!
        val all = listOf(
            parts("photo", photo), parts("very large", large),
            Shown("drawing", SvgDrawing.draw(drawing, SvgAsk(2048))!!.asImageBitmap(), null) { SvgDrawing.draw(drawing, SvgAsk(0, it))?.asImageBitmap() },
        )
        var now by mutableStateOf<Shown?>(null)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(2_000)
        var activity: MainActivity? = null
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
            activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // or it gets dark in the middle
            activity!!.setContent {
                now?.let { key(it) { PhotoViewerContent(it.whole, "marks", 100, false, {}, PhotoActions({}, {}, {}, {}), {}, it.sharpen, it.pixels) } }
            }
        }
        val wrong = mutableListOf<String>()
        try {
            for (one in all) {
                instrumentation.runOnMainSync { now = one }
                // A slow phone takes its time for the first one.
                val first = (1..12).firstNotNullOfOrNull { SystemClock.sleep(900); spot(true) }!!
                fun far(what: String, spot: Spot?, x: Float, y: Float, most: Float) {
                    val by = spot?.let { hypot(it.x - x, it.y - y) } ?: 9999f
                    tell("${one.kind}: $what: %.1f pixels off".format(by))
                    if (by > most) wrong += "${one.kind} $what $by"
                }
                // The fingers may begin to zoom only after a few pixels, which moves nothing.
                val held = pinch(first.x, first.y, 120f, 620f, -60f, 90f) { spot(true) }
                far("between the fingers", held, first.x - 60, first.y + 90, 3f)
                SystemClock.sleep(60)
                if (held != null) far("fingers lifted", spot(true), held.x, held.y, 1.5f)
                SystemClock.sleep(1_500)
                if (held != null) far("sharp", spot(true), held.x, held.y, 1.5f)
                val out = pinch(first.x - 60, first.y + 90, 500f, 300f, 30f, 0f) { spot(true) }
                far("zoomed out a little", out, first.x - 30, first.y + 90, 3f)
                repeat(6) { drag(200f, 300f, 700f, 900f) }
                SystemClock.sleep(1_200)
                val corner = spot(false)
                tell("${one.kind}: corner at ${corner?.left} ${corner?.top}")
                if (corner == null || corner.left > 2) wrong += "${one.kind} corner $corner"
                doubleTap(400f, 600f)
                SystemClock.sleep(500)
                far("back after a double tap", spot(true), first.x, first.y, 1.5f)
                doubleTap(first.x, first.y)
                SystemClock.sleep(1_200)
                far("double tap on the mark", spot(true), first.x, first.y, 3f)
            }
        } finally {
            instrumentation.runOnMainSync { now = null; activity?.finish() }
            photo.close(); large.close(); folder.deleteRecursively()
        }
        assertTrue(wrong.joinToString(), wrong.isEmpty())
    }
}
