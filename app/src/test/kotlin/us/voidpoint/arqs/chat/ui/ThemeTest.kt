package us.voidpoint.arqs.chat.ui

import android.app.Application
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Appearance
import us.voidpoint.arqs.chat.contract.DEFAULT_THEME

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThemeTest {
    private fun contrast(a: Color, b: Color): Float {
        val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
        return (high + .05f) / (low + .05f)
    }

    private fun each(check: (String, ColorScheme, Boolean) -> Unit) = PALETTES.forEach { palette ->
        for (dark in listOf(false, true)) check("${palette.name} ${if (dark) "dark" else "light"}", colors(palette, dark), dark)
    }

    private fun ColorScheme.grounds() = mapOf(
        "background" to background, "surface" to surface, "received" to surfaceVariant, "own" to primaryContainer,
        "selection" to secondaryContainer, "bright" to surfaceBright, "dim" to surfaceDim, "lowest" to surfaceContainerLowest,
        "low" to surfaceContainerLow, "container" to surfaceContainer, "high" to surfaceContainerHigh,
        "highest" to surfaceContainerHighest,
    )

    @Test fun textCanBeReadEverywhere() {
        val wrong = mutableListOf<String>()
        each { name, scheme, _ ->
            fun need(what: String, on: Color, ground: Color, least: Float = 4.5f) {
                val found = contrast(on, ground)
                if (found < least) wrong += "$name: $what %.2f".format(found)
            }
            with(scheme) {
                val texts = mapOf("text" to onSurface, "small text" to onSurfaceVariant, "button" to primary, "error" to error)
                for ((what, color) in texts) for ((where, ground) in grounds()) need("$what on $where", color, ground)
                need("text on highlight", onTertiaryContainer, tertiaryContainer)
                need("small text on highlight", onSurfaceVariant, tertiaryContainer)
                need("error mark on highlight", error, tertiaryContainer, 3f)
                need("on primary", onPrimary, primary)
                need("on own", onPrimaryContainer, primaryContainer)
                need("on secondary", onSecondary, secondary)
                need("on selection", onSecondaryContainer, secondaryContainer)
                need("on tertiary", onTertiary, tertiary)
                need("on error", onError, error)
                need("on error container", onErrorContainer, errorContainer)
                need("button on highlight", primary, tertiaryContainer, 4f)
                need("on inverse", inverseOnSurface, inverseSurface)
                need("button on inverse", inversePrimary, inverseSurface)
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun controlsAndTheReadBadgeAreClear() {
        val wrong = mutableListOf<String>()
        each { name, scheme, dark ->
            fun need(what: String, on: Color, ground: Color) {
                val found = contrast(on, ground)
                if (found < 3) wrong += "$name: $what %.2f".format(found)
            }
            for ((where, ground) in scheme.grounds() - "own" - "selection") need("outline on $where", scheme.outline, ground)
            val read = readColors(dark)
            need("read badge on own", read.badge, scheme.primaryContainer)
            need("read badge on highlight", read.badge, scheme.tertiaryContainer)
            need("mark in the read badge", read.mark, read.badge)
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun ownMessagesDoNotLookLikeReceivedOnes() = each { name, scheme, _ ->
        val (a, b) = scheme.primaryContainer to scheme.surfaceVariant
        assertTrue(name, abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue) > .15f)
        assertTrue("$name highlight", scheme.tertiaryContainer != a)
    }

    /** Only red, the ground behind dialogs and plain white may be what Material would use. */
    @Test fun nothingIsLeftOfMaterialsOwnColors() {
        val roles = ColorScheme::class.java.methods.filter {
            it.parameterCount == 0 && it.name.startsWith("get") && it.name.contains("-0d7_KjU")
        }
        assertTrue("found ${roles.size}", roles.size >= 36)
        each { name, scheme, dark ->
            val material = if (dark) darkColorScheme() else lightColorScheme()
            val left = roles.filter { it.invoke(scheme) == it.invoke(material) }.map { it.name.removePrefix("get").substringBefore('-') }
            assertEquals(
                name, emptyList<String>(), left - setOf("Error", "OnError", "ErrorContainer", "OnErrorContainer", "Scrim", "SurfaceContainerLowest"),
            )
        }
    }

    @Test fun savedChoicesMoveOver() {
        assertEquals("Plum", palette(0xFF6750A4.toInt())?.name)
        assertEquals("Forest", palette(0xFF00695C.toInt())?.name)
        assertEquals("Blue", palette(0xFF1E5AA8.toInt())?.name)
        assertEquals("Amber", palette(0xFF8A5100.toInt())?.name)
        assertEquals("Forest", palette(DEFAULT_THEME)?.name)
        assertNull("the phone's own", palette(null))
        assertEquals(listOf("Plum", "Forest", "Blue", "Amber", "Match my phone"), themeChoices().map { it.first })
    }

    @Test @Config(sdk = [30]) fun androidBeforeTwelveHasNoColorsToMatch() {
        assertEquals("Forest", palette(null)?.name)
        assertEquals(listOf("Plum", "Forest", "Blue", "Amber"), themeChoices().map { it.first })
    }

    /** Android fills the screen with these before the app can, so the app must go on with the same color. */
    @Test fun theStartLooksLikeTheApp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (night in listOf(false, true)) {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            })
            for (palette in PALETTES) for (appearance in Appearance.entries) {
                val dark = appearance == Appearance.Dark || appearance == Appearance.System && night
                val style = ContextThemeWrapper(context, startTheme(appearance, palette))
                    .obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground, android.R.attr.windowLightStatusBar))
                val name = "${palette.name} $appearance night=$night"
                assertEquals(name, Integer.toHexString(colors(palette, dark).background.toArgb()), Integer.toHexString(style.getColor(0, 0)))
                assertEquals(name, !dark, style.getBoolean(1, dark))
                style.recycle()
            }
        }
    }

    @Test fun theLastLookIsKept() {
        val look = LastLook(ApplicationProvider.getApplicationContext<Application>())
        assertEquals(DEFAULT_THEME, look.theme)
        assertEquals(Appearance.System, look.appearance)
        look.keep(Appearance.Dark, null)
        assertNull(look.theme)
        look.keep(Appearance.Light, PALETTES[0].id)
        assertEquals(PALETTES[0].id, look.theme)
        assertEquals(Appearance.Light, look.appearance)
    }
}
