package us.voidpoint.arqs.chat.ui

import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*
import us.voidpoint.arqs.chat.ui.logic.PictureSlot.*

class PicturesTest {
    private fun message(direction: Direction, at: String, n: Long) = Message(
        MessageId(UUID(0, n)), direction, "m$n", n, Instant.parse(at), null, null, null,
    )

    /** Written oldest first, returned newest first like a history page. */
    private fun history(vararg directions: Direction) =
        directions.mapIndexed { i, it -> message(it, "2026-01-01T10:0$i:00Z", i.toLong()) }.reversed()

    private fun slots(messages: List<Message>, own: Boolean) =
        messages.indices.map { pictureSlot(messages, it, own, ZoneOffset.UTC) }.reversed()

    private val mine = Direction.Outgoing
    private val theirs = Direction.Incoming

    @Test fun onePicturePerRunFromTheSamePerson() {
        val messages = history(theirs, theirs, theirs, mine, mine, theirs)
        assertEquals(listOf(Space, Space, Picture, Space, Picture, Picture), slots(messages, own = true))
    }

    @Test fun ownerWithoutPictureShowsNothingAndContactKeepsInitials() {
        val messages = history(theirs, mine, mine, theirs, theirs)
        assertEquals(listOf(Picture, None, None, Space, Picture), slots(messages, own = false))
    }

    @Test fun aNewDayStartsANewRun() {
        val messages = listOf(
            message(theirs, "2026-01-02T00:01:00Z", 1),
            message(theirs, "2026-01-01T23:59:00Z", 0),
        )
        assertEquals(listOf(Picture, Picture), slots(messages, own = false))
    }

    @Test fun cacheLoadsEachKeyOnceForConcurrentRows() = runTest {
        var loads = 0
        val cache = LoadCache<String, String>(2) { loads++; yield(); it.uppercase() }
        assertNull(cache.peek("a"))
        val rows = List(3) { async { cache.get("a") } }
        rows.forEach { assertEquals("A", it.await()) }
        assertEquals("A", cache.peek("a"))
        assertEquals(1, loads)
    }

    @Test fun cacheEvictsLeastRecentlyUsedAndRetriesFailures() = runTest {
        var fail = true
        val cache = LoadCache<String, String>(2) { if (it == "x" && fail) null else it }
        assertNull(cache.get("x"))
        fail = false
        assertEquals("x", cache.get("x"))
        cache.get("b")
        cache.get("x")
        cache.get("c")
        assertNull(cache.peek("b"))
        assertEquals("x", cache.peek("x"))
    }
}
