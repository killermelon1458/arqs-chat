package us.voidpoint.arqs.chat.svg

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.ui.seenPart

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class SvgDrawingTest {
    private val paper = 0xFFF2F2F2.toInt()

    /** As the service does it, on a thread with a stack of its own. */
    private fun draw(bytes: ByteArray, ask: SvgAsk = SvgAsk(400)): Bitmap? {
        var result: Result<Bitmap?>? = null
        Thread(null, { result = runCatching { SvgDrawing.draw(bytes, ask) } }, "svg", 16L shl 20).apply { start(); join() }
        return result!!.getOrThrow()
    }

    @Test fun drawsOnALightGroundInItsOwnShape() {
        val drawn = draw(SvgSamples.plain)!!
        assertEquals(400 to 200, drawn.width to drawn.height)
        assertEquals(Color.RED, drawn.getPixel(100, 100))
        assertEquals(paper, drawn.getPixel(220, 20))
        assertEquals(Color.BLACK, drawn.getPixel(300, 100))
    }

    @Test fun aPartIsDrawnAnewAndNotEnlarged() {
        val part = draw(SvgSamples.plain, SvgAsk(0, SvgPart(.7f, .4f, .8f, .6f, 1000, 1000)))!!
        assertEquals(1000 to 1000, part.width to part.height)
        // The square is from 725 to 775 of 1000 wide and 45 to 55 of 100 high.
        assertEquals(Color.BLACK, part.getPixel(251, 251))
        assertEquals("its edge is sharp", paper, part.getPixel(248, 500))
        assertEquals(Color.BLACK, part.getPixel(748, 748))
        assertEquals(paper, part.getPixel(752, 500))
        assertNull(draw(SvgSamples.plain, SvgAsk(0, SvgPart(.5f, .5f, .5f, .5f, 10, 10))))
        assertNull(draw(SvgSamples.plain, SvgAsk(0, SvgPart(0f, 0f, 1f, 1f, 100_000, 10))))
    }

    @Test fun ordinaryDrawingsAreShown() {
        val rich = draw(SvgSamples.rich)!!
        assertTrue("the gradient in the circle", rich.getPixel(130, 100) !in listOf(paper, Color.BLACK))
        assertEquals("outside the circle", paper, rich.getPixel(196, 196))
        assertEquals("the picture inside", Color.CYAN, rich.getPixel(380, 20))
        val icon = draw(SvgSamples.icon)!!
        assertEquals(400 to 400, icon.width to icon.height)
        assertEquals(paper, icon.getPixel(5, 5))
        val noSize = draw(SvgSamples.svg("""<rect width="300" height="150"/>""", ""))!!
        assertEquals(2, noSize.width / noSize.height)
        assertEquals(Color.BLACK, noSize.getPixel(395, 195))
        assertEquals(Color.BLUE, draw(SvgSamples.hugeCanvas)!!.getPixel(200, 200))
        assertNotNull(draw(SvgSamples.nested(90)))
    }

    @Test fun limitsHold() {
        assertNull(draw(SvgSamples.nested(SvgDrawing.MAX_DEPTH)))
        assertNull(draw(SvgSamples.nested(200_000)))
        assertNotNull(draw(SvgSamples.many(10_000)))
        assertNull(draw(SvgSamples.many(SvgDrawing.MAX_ELEMENTS)))
        assertNull(draw(SvgSamples.plain + " ".repeat(SvgDrawing.MAX_BYTES).toByteArray()))
        assertNull(draw(SvgSamples.hugePicture))
        assertNull(draw(SvgSamples.manyLayers))
    }

    @Test fun nothingFromOutsideAndNoDefinitions() {
        assertNull(draw(SvgSamples.entities))
        assertNull(draw(SvgSamples.outsideEntity))
        SvgSamples.outside.forEach { (what, file) -> assertNull(what, draw(file)) }
    }

    @Test fun brokenAndCircularFilesEndQuietly() {
        SvgSamples.broken.forEach { (what, file) -> assertNull(what, draw(file)) }
        // Whether these give a picture does not matter; that they end does.
        draw(SvgSamples.refersToItself)
        draw(SvgSamples.patternOfItself)
        draw(SvgSamples.clipOfItself)
    }

    @Test fun toldByItsContent() {
        for (yes in listOf(SvgSamples.plain, SvgSamples.icon, SvgSamples.entities, "\uFEFF <svg:svg xmlns:svg=\"a\"/>".toByteArray(), "<svg>".toByteArray())) {
            assertTrue(String(yes).take(40), looksLikeSvg(yes))
        }
        for (no in listOf("", "<svg", "<svgs/>", "text <svg/>", "<html><svg/></html>", "<!-- <svg/>", "<?xml?>", "<!DOCTYPE svg", "\u0000<svg/>")) {
            assertFalse(no, looksLikeSvg(no.toByteArray()))
        }
        assertFalse(looksLikeSvg(ByteArray(100_000) { '<'.code.toByte() }))
    }

    @Test fun theViewerAsksForWhatItShows() {
        assertNull(seenPart(IntSize(100, 200), 1f, 1f, Offset.Zero))
        assertNull(seenPart(IntSize.Zero, 1f, 2f, Offset.Zero))
        // A square in a tall window, twice as large: all of the width's middle half, and all its height's middle.
        val (place, part) = seenPart(IntSize(100, 200), 1f, 2f, Offset.Zero)!!
        assertEquals(Rect(25f, 50f, 75f, 150f), place)
        assertEquals(SvgPart(.25f, 0f, .75f, 1f, 100, 200), part)
        // Moved right by half the window: its left half is seen.
        val (left, moved) = seenPart(IntSize(100, 200), 1f, 2f, Offset(50f, 0f))!!
        assertEquals(Rect(0f, 50f, 50f, 150f), left)
        assertEquals(SvgPart(0f, 0f, .5f, 1f, 100, 200), moved)
        assertNull("moved off the picture", seenPart(IntSize(100, 1000), 1f, 4f, Offset(0f, 1500f)))
    }
}
