package us.voidpoint.arqs.chat.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.luminance

import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

class PresentationTest {
    private fun mark(evidence: Evidence?, status: SendStatus?) = delivery(Direction.Outgoing, evidence, status)?.mark

    @Test fun deliveryStatesAreDistinct() {
        assertNull(delivery(Direction.Incoming, Evidence.Read, null))
        assertEquals(DeliveryMark.Pending, mark(Evidence.Queued, SendStatus.Queued))
        assertEquals(DeliveryMark.Sent, mark(Evidence.ServerAccepted, SendStatus.Sending))
        assertEquals(DeliveryMark.Delivered, mark(Evidence.PeerAccepted, SendStatus.Settled))
        assertEquals(DeliveryMark.Read, mark(Evidence.Read, SendStatus.Settled))
        assertEquals(DeliveryMark.Failed, mark(Evidence.Queued, SendStatus.Failed))
        assertEquals(DeliveryMark.Unconfirmed, mark(Evidence.ServerAccepted, SendStatus.ConfirmationUnknown))
    }

    @Test fun lateReceiptResolvesUncertainty() {
        assertEquals(DeliveryMark.Delivered, mark(Evidence.PeerAccepted, SendStatus.ConfirmationUnknown))
        assertEquals(DeliveryMark.Read, mark(Evidence.Read, SendStatus.Failed))
    }

    @Test fun labelsNeverRelyOnColor() {
        val labels = listOf(Evidence.PeerAccepted, Evidence.Read).map { delivery(Direction.Outgoing, it, null)!!.label }
        assertEquals(2, labels.toSet().size)
    }

    private fun contrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)

    @Test fun readBadgeStandsOutFromEveryThemeSurface() {
        // Dynamic schemes keep light containers at tone 90 or above and dark ones at tone 30 or below.
        val light = listOf(1f, .763f, lightColorScheme().surface.luminance(),
            lightColorScheme().primaryContainer.luminance(), lightColorScheme().surfaceVariant.luminance())
        val dark = listOf(0f, .0625f, darkColorScheme().surface.luminance())
        for ((isDark, backgrounds) in listOf(false to light, true to dark)) {
            val colors = readColors(isDark)
            for (background in backgrounds) {
                assertTrue(contrast(colors.badge.luminance(), background) >= 3f)
            }
            assertTrue(contrast(colors.badge.luminance(), colors.mark.luminance()) >= 4.5f)
        }
    }

    @Test fun sendGateFollowsRouteAndTrust() {
        assertTrue(sendGate(Trust.Verified, Route.Active, false).allowed)
        Route.entries.filter { it != Route.Active && it != Route.Unavailable }
            .forEach { assertFalse(sendGate(Trust.Verified, it, false).allowed) }
        val missing = sendGate(Trust.Verified, Route.Unavailable, false)
        assertTrue("texts are queued", missing.allowed)
        assertFalse("files and retries are not", missing.live)
        Trust.entries.filter { it != Trust.Verified }.forEach { assertFalse(sendGate(it, Route.Active, false).allowed) }
        assertEquals(RouteHelp.Unblock, sendGate(Trust.Verified, Route.Active, true).help)
        Route.entries.filter { it != Route.Active }
            .forEach { assertEquals(RouteHelp.FixLink, sendGate(Trust.Verified, it, false).help) }
        assertEquals("without trust only a pairing helps", RouteHelp.ReviewTrust, sendGate(Trust.Revoked, Route.Missing, false).help)
        val open = sendGate(Trust.Verified, Route.Active, false)
        assertFalse(canSend(open, "  ", false))
        assertFalse(canSend(open, "hi", true))
        assertTrue(canSend(open, "hi", false))
    }

    @Test fun serverOriginRequiresBareHttps() {
        assertEquals("https://example.org", httpsOrigin(" https://Example.org/ "))
        assertEquals("https://example.org:8443", httpsOrigin("https://example.org:8443"))
        listOf("http://example.org", "example.org", "https://u@example.org", "https://example.org/path",
            "https://example.org?q=1", "https://", "").forEach { assertNull(it, httpsOrigin(it)) }
    }

    @Test fun namesAreBounded() {
        assertNotNull(nameProblem("  "))
        assertNotNull(nameProblem("é".repeat(129)))
        assertNull(nameProblem("é".repeat(128)))
        assertEquals("AB", initials("ada  bell carr"))
        assertEquals("?", initials(" "))
    }

    @Test fun dayBoundariesAndOrdering() {
        val noon = Instant.parse("2026-01-02T12:00:00Z")
        assertTrue(startsDay(null, noon, ZoneOffset.UTC))
        assertFalse(startsDay(noon.minusSeconds(3600), noon, ZoneOffset.UTC))
        assertTrue(startsDay(noon.minusSeconds(86_400), noon, ZoneOffset.UTC))
        fun summary(n: Long, at: Instant?, draft: Draft? = null) = ConversationSummary(
            ConversationId(UUID(0, n)), ContactId(UUID(0, n)), "n", null, "last", at, 0, false, Trust.Verified,
            Route.Active, draft, null,
        )
        val rows = ordered(listOf(summary(3, null), summary(2, noon), summary(1, noon)))
        assertEquals(listOf(1L, 2L, 3L), rows.map { it.id.value.leastSignificantBits })
        assertEquals("Draft: wip", preview(summary(1, noon, Draft("wip", null))))
    }

    @Test fun errorsHaveDistinctSafeText() {
        val texts = ErrorCode.entries.map { errorText(ChatError(it, false, NextAction.None)) }
        assertEquals(texts.size, texts.toSet().size)
    }

    @Test fun savedNavigationCarriesOnlyIds() {
        val screens = listOf(
            Screen.Conversations, Screen.Search, Screen.NewChat, Screen.Settings,
            Screen.Chat(ConversationId(UUID(0, 1)), ContactId(UUID(0, 2))),
            Screen.Chat(ConversationId(UUID(0, 1)), ContactId(UUID(0, 2)), MessageId(UUID(0, 3))),
            Screen.Contact(ContactId(UUID(0, 4))), Screen.Pairing(SessionId(UUID(0, 5))),
        )
        screens.forEach { assertEquals(it, decode(encode(it))) }
        assertNull(decode("chat/nope"))
        assertNull(decode("unknown"))
    }
}
