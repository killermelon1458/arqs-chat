package us.voidpoint.arqs.chat.ui

import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.PicturePart
import us.voidpoint.arqs.chat.ui.logic.*

class PictureCropTest {
    private val sizes = listOf(2048 to 1536, 1536 to 2048, 2048 to 20, 20 to 2048, 1 to 1, 3 to 2, 1000 to 1000, 2048 to 1, 1 to 2048)

    private fun assertFills(part: PicturePart, width: Int, height: Int) {
        val half = part.side(width, height) / 2
        for ((at, length) in listOf(part.x to width, part.y to height)) {
            assertTrue("$part in $width x $height", at * length - half >= -.01f && at * length + half <= length + .01f)
        }
        assertTrue("$part", part.zoom in 1f..MOST_ZOOM)
    }

    @Test fun thePictureAlwaysFillsTheFrame() {
        val random = java.util.Random(7)
        for ((width, height) in sizes) {
            var part = PicturePart.Middle
            assertFills(part, width, height)
            repeat(500) {
                part = part.moved(
                    width, height, random.nextFloat() * 4 - 2, random.nextFloat() * 4 - 2, .3f + random.nextFloat() * 2,
                    random.nextFloat() - .5f, random.nextFloat() - .5f,
                )
                assertFills(part, width, height)
            }
        }
    }

    @Test fun aWidePictureMovesOnlySidewaysUntilItIsZoomed() {
        val right = PicturePart.Middle.moved(2000, 1000, .25f, .25f)
        assertEquals(.375f, right.x, 1e-4f) // The picture follows the finger, so the frame sees more of its left.
        assertEquals(.5f, right.y, 1e-4f)
        assertEquals(.25f, PicturePart.Middle.moved(2000, 1000, 9f, 0f).x, 1e-4f)
        assertEquals(.625f, PicturePart.Middle.moved(2000, 1000, 0f, -.25f, 2f).y, 1e-4f)
    }

    @Test fun whatIsUnderTheFingersStaysThere() {
        val before = PicturePart(.5f, .5f, 2f)
        val after = before.moved(1000, 1000, .1f, 0f, 1.5f, .2f, -.1f)
        fun at(part: PicturePart, x: Float, y: Float) = part.x * 1000 + x * part.side(1000, 1000) to part.y * 1000 + y * part.side(1000, 1000)
        assertEquals(at(before, .2f, -.1f).first, at(after, .3f, -.1f).first, .01f)
        assertEquals(at(before, .2f, -.1f).second, at(after, .3f, -.1f).second, .01f)
    }

    @Test fun aDraftIsFoundAgainAndADamagedOneIsNot() {
        val name = java.util.UUID.randomUUID().toString()
        for (draft in listOf(PictureDraft("own", name, PicturePart(.25f, .75f, 1.5f)), PictureDraft("setup", name, PicturePart.Middle, PicturePart(.1f, .2f, 5f)))) {
            assertEquals(draft, PictureDraft.decode(draft.encode()))
        }
        for (bad in listOf("", "own", "own|$name", "own|../../x|0.5|0.5|1", "own|$name|0.5|0.5|0", "own|$name|NaN|0.5|1", "own|$name|0.5|0.5")) {
            assertNull(bad, PictureDraft.decode(bad))
        }
    }

    @Test fun whatIsSpoken() {
        assertEquals("Zoom 1.5. The frame is 25 percent from the left and 75 percent from the top.", PicturePart(.25f, .75f, 1.5f).spoken())
    }
}
