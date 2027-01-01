package us.voidpoint.arqs.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.svg.SvgPart

/** The photo viewer enlarges what is under the fingers, and shows no more empty space than it must. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class ZoomTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val area = IntSize(1000, 2000)

    /** Which place of the fitted picture, from the middle of the window, is seen at [at]. */
    private fun Zoom.under(at: Offset, area: IntSize = this@ZoomTest.area) = (at - Offset(area.width / 2f, area.height / 2f) - offset) / scale

    private fun same(what: String, one: Offset, other: Offset, by: Float = .01f) =
        assertTrue("$what: $one and $other", (one - other).getDistance() <= by)

    @Test fun thePlaceBetweenTheFingersStaysBetweenThem() {
        // As high as the window, so that it can move both ways.
        var zoom = Zoom().moved(area, .5f, 50f, Offset(500f, 1000f), by = 4f)
        var at = Offset(300f, 1500f)
        val place = zoom.under(at)
        for ((by, pan) in listOf(1.3f to Offset.Zero, 1.1f to Offset(40f, -25f), .8f to Offset(-10f, 5f), 3f to Offset(7f, 90f), .5f to Offset(0f, -60f))) {
            zoom = zoom.moved(area, .5f, 50f, at, pan, by)
            at += pan
            same("$by $pan", place, zoom.under(at))
        }
    }

    @Test fun aTapEnlargesThePlaceThatWasTapped() {
        val at = Offset(200f, 1700f)
        val zoom = Zoom().moved(area, .5f, 8f, at, by = 3f)
        assertEquals(3f, zoom.scale, 0f)
        same("tapped", Zoom().under(at), zoom.under(at))
    }

    @Test fun atTheEndsOfTheZoomNothingMoves() {
        val most = Zoom().moved(area, .5f, 8f, Offset(100f, 100f), by = 20f)
        assertEquals(8f, most.scale, 0f)
        same("still at the most", most.offset, most.moved(area, .5f, 8f, Offset(900f, 1900f), by = 2f).offset)
        assertEquals("back in the middle", Zoom(), most.moved(area, .5f, 8f, Offset(900f, 1900f), Offset(50f, 50f), .01f))
        assertEquals("no window yet", Zoom(), Zoom().moved(IntSize.Zero, .5f, 8f, Offset.Zero, by = 3f))
    }

    @Test fun eachEdgeIsReachedAndNoneIsPassed() {
        // A wide picture in a tall window: 1000 by 500, so twice as large it is still lower than the window.
        val wide = Zoom().moved(area, 2f, 20f, Offset(500f, 1000f), by = 2f)
        val moved = wide.moved(area, 2f, 20f, Offset.Zero, Offset(9_000f, 9_000f))
        assertEquals("its left edge at the window's, and in the middle of the height", Offset(500f, 0f), moved.offset)
        // Eight times as large it is 8000 by 4000.
        val large = Zoom().moved(area, 2f, 20f, Offset(500f, 1000f), by = 8f)
        assertEquals(Offset(3_500f, 1_000f), large.moved(area, 2f, 20f, Offset.Zero, Offset(9_000f, 9_000f)).offset)
        assertEquals(Offset(-3_500f, -1_000f), large.moved(area, 2f, 20f, Offset.Zero, Offset(-9_000f, -9_000f)).offset)
    }

    @Test fun turningTheDeviceKeepsThePlaceInTheMiddle() {
        val zoom = Zoom().moved(area, 1f, 20f, Offset(300f, 800f), by = 10f)
        val turned = IntSize(2000, 1000)
        // The picture is fitted to 1000 by 1000 in both.
        same("middle", zoom.under(Offset(500f, 1000f)), zoom.turned(area, turned, 1f, 20f).under(Offset(1000f, 500f), turned))
        assertEquals(Zoom(), Zoom().turned(area, turned, 1f, 20f))
        assertEquals(zoom, zoom.turned(IntSize.Zero, turned, 1f, 20f))
    }

    /** What is cut out of a photo lies exactly where it is drawn, or the picture would move when it gets sharp. */
    @Test fun thePartOfAPhotoIsMadeOfWholePixels() {
        val random = Random(7)
        val window = IntSize(2560, 1600)
        for (pixels in listOf(IntSize(45_680, 28_406), IntSize(4_000, 3_000), IntSize(3_000, 4_000), IntSize(50, 70))) repeat(500) {
            val ratio = pixels.width.toFloat() / pixels.height
            val zoom = Zoom().moved(window, ratio, 200f, Offset(random.nextFloat() * 2560, random.nextFloat() * 1600), by = 1.1f + random.nextFloat() * mostZoom(window, pixels))
            val (place, part) = seenPart(window, ratio, zoom.scale, zoom.offset, pixels)!!
            // As the decoders do it.
            val left = floor(part.left * pixels.width)
            val right = ceil(part.right * pixels.width)
            val top = floor(part.top * pixels.height)
            val bottom = ceil(part.bottom * pixels.height)
            assertTrue("$part", left >= 0 && top >= 0 && right <= pixels.width && bottom <= pixels.height)
            val width = minOf(2560f, 1600 * ratio)
            val one = width / pixels.width
            val corner = Offset((2560 - width) / 2, (1600 - width / ratio) / 2)
            same("$pixels $zoom corner", (corner + Offset(left, top) * one) * zoom.scale, place.topLeft * zoom.scale, .5f)
            same("$pixels $zoom end", (corner + Offset(right, bottom) * one) * zoom.scale, place.bottomRight * zoom.scale, .5f)
        }
    }

    private fun viewer(): MutableList<SvgPart> {
        val asked = mutableListOf<SvgPart>()
        compose.setContent {
            MaterialTheme {
                PhotoViewerContent(
                    ImageBitmap(400, 800), "tower.jpg", 100, false, {}, PhotoActions({}, {}, {}, {}), {}, { asked += it; ImageBitmap(1, 1) }, IntSize(4_000, 8_000),
                )
            }
        }
        return asked
    }

    private fun settle() = repeat(3) { compose.waitForIdle(); compose.mainClock.advanceTimeBy(500) }

    @Test fun twoFingersEnlargeWhatIsBetweenThem() {
        val asked = viewer()
        var width = 0
        var height = 0
        compose.onNodeWithTag("photo").performTouchInput {
            width = this.width
            height = this.height
            // About a place at three quarters of the width and of the height.
            val middle = Offset(width * .75f, height * .75f)
            val aside = Offset(20f, 0f)
            down(0, middle - aside)
            down(1, middle + aside)
            for (i in 2..10) {
                updatePointerTo(0, middle - aside * i.toFloat())
                updatePointerTo(1, middle + aside * i.toFloat())
                move()
            }
            up(0)
            up(1)
        }
        settle()
        val part = asked.last()
        // The picture is as wide as half the height; the place keeps its share of what is seen.
        val fitted = minOf(width.toFloat(), height / 2f)
        val before = (width * .75f - (width - fitted) / 2) / fitted
        val now = part.left + .75f * width / part.width * (part.right - part.left)
        assertTrue("enlarged: $part", part.right - part.left < .6f)
        assertEquals("$part", before, now, .01f)
        val beforeY = (height * .75f - (height - fitted * 2) / 2) / (fitted * 2)
        assertEquals("$part", beforeY, part.top + .75f * height / part.height * (part.bottom - part.top), .01f)
    }

    @Test fun aDoubleTapEnlargesItsPlace() {
        val asked = viewer()
        compose.onNodeWithTag("photo").performTouchInput { doubleClick(Offset(width * .9f, height * .9f)) }
        settle()
        val part = asked.last()
        assertTrue("the lower right corner is seen: $part", part.right > .9f && part.bottom > .9f && part.left > .5f && part.top > .5f)
    }
}
