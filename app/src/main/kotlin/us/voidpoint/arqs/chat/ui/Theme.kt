package us.voidpoint.arqs.chat.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import androidx.annotation.StyleRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import us.voidpoint.arqs.chat.R
import us.voidpoint.arqs.chat.contract.Appearance
import us.voidpoint.arqs.chat.contract.DEFAULT_THEME

/**
 * A color theme for the whole app, made of three colors. [id] is what the preferences keep; [before] is what
 * they kept for the accent that this theme replaced.
 */
class Palette(val name: String, val id: Int, val before: Int, val base: Color, val accent: Color, val foreground: Color)

val PALETTES = listOf(
    Palette("Plum", 0xFF39234F.toInt(), 0xFF6750A4.toInt(), Color(0xFF39234F), Color(0xFFD1A0FF), Color(0xFFFFF4FF)),
    Palette("Forest", DEFAULT_THEME, 0xFF00695C.toInt(), Color(0xFF123B32), Color(0xFF83D6A1), Color(0xFFE8FFF2)),
    Palette("Blue", 0xFF16324F.toInt(), 0xFF1E5AA8.toInt(), Color(0xFF16324F), Color(0xFF8CC4FF), Color(0xFFF2F8FF)),
    Palette("Amber", 0xFF4A2C0A.toInt(), 0xFF8A5100.toInt(), Color(0xFF4A2C0A), Color(0xFFFFC266), Color(0xFFFFF7EA)),
)

/** Android has colors of its own from version 12 on. */
val phoneHasColors get() = Build.VERSION.SDK_INT >= 31

/** The theme of a saved choice, or null for the phone's own colors. */
fun palette(saved: Int?): Palette? = when {
    saved == null && phoneHasColors -> null
    else -> PALETTES.find { saved == it.id || saved == it.before } ?: PALETTES.first { it.id == DEFAULT_THEME }
}

/** What Settings offers, with what is saved for it. Named so that a choice is readable without seeing the color. */
fun themeChoices(): List<Pair<String, Int?>> =
    PALETTES.map { it.name to it.id } + if (phoneHasColors) listOf("Match my phone" to null) else emptyList()

private fun Color.to(other: Color, part: Float) = Color(
    red + (other.red - red) * part, green + (other.green - green) * part, blue + (other.blue - blue) * part,
)

/** Every role is set, so that none of Material's own purple is left. ThemeTest checks that and the contrasts. */
fun colors(palette: Palette, dark: Boolean): ColorScheme {
    val base = palette.base
    val accent = palette.accent
    val text = palette.foreground
    val deep = base.to(Color.Black, .3f)
    return if (dark) {
        val ground = base.to(Color.Black, .55f)
        darkColorScheme(
            primary = accent, onPrimary = deep,
            // Own messages.
            primaryContainer = base.to(accent, .18f), onPrimaryContainer = text,
            inversePrimary = base.to(accent, .15f),
            secondary = accent.to(text, .3f), onSecondary = deep,
            secondaryContainer = base.to(accent, .13f), onSecondaryContainer = text,
            tertiary = accent.to(text, .55f), onTertiary = deep,
            // What stands out for a moment: a message that was jumped to, a banner.
            tertiaryContainer = base.to(accent, .25f), onTertiaryContainer = text,
            background = ground, onBackground = text,
            surface = ground, onSurface = text,
            // Messages of others.
            surfaceVariant = base, onSurfaceVariant = text.to(base, .14f),
            surfaceTint = accent,
            inverseSurface = text, inverseOnSurface = base,
            outline = accent.to(base, .25f), outlineVariant = base.to(accent, .22f),
            scrim = Color.Black,
            surfaceBright = base.to(text, .12f), surfaceDim = ground,
            surfaceContainerLowest = base.to(Color.Black, .68f), surfaceContainerLow = base.to(Color.Black, .42f),
            surfaceContainer = base.to(Color.Black, .3f), surfaceContainerHigh = base,
            surfaceContainerHighest = base.to(accent, .08f),
            primaryFixed = accent, primaryFixedDim = accent.to(base, .15f), onPrimaryFixed = deep, onPrimaryFixedVariant = base,
            secondaryFixed = accent.to(text, .5f), secondaryFixedDim = accent.to(text, .3f),
            onSecondaryFixed = deep, onSecondaryFixedVariant = base,
            tertiaryFixed = accent.to(text, .7f), tertiaryFixedDim = accent.to(text, .55f),
            onTertiaryFixed = deep, onTertiaryFixedVariant = base,
        )
    } else {
        val ground = text.to(Color.White, .4f)
        lightColorScheme(
            primary = base, onPrimary = text,
            primaryContainer = text.to(accent, .46f), onPrimaryContainer = base,
            inversePrimary = accent,
            secondary = base.to(accent, .15f), onSecondary = text,
            secondaryContainer = text.to(accent, .36f), onSecondaryContainer = base,
            tertiary = base.to(accent, .25f), onTertiary = text,
            tertiaryContainer = text.to(accent, .8f), onTertiaryContainer = base,
            background = ground, onBackground = base,
            surface = ground, onSurface = base,
            surfaceVariant = text.to(base, .09f), onSurfaceVariant = base.to(text, .14f),
            surfaceTint = base,
            inverseSurface = base, inverseOnSurface = text,
            outline = base.to(text, .35f), outlineVariant = text.to(base, .2f),
            scrim = Color.Black,
            surfaceBright = ground, surfaceDim = text.to(base, .14f),
            surfaceContainerLowest = Color.White, surfaceContainerLow = text.to(base, .02f),
            surfaceContainer = text.to(base, .045f), surfaceContainerHigh = text.to(base, .07f),
            surfaceContainerHighest = text.to(base, .1f),
            primaryFixed = accent, primaryFixedDim = accent.to(base, .15f), onPrimaryFixed = deep, onPrimaryFixedVariant = base,
            secondaryFixed = accent.to(text, .5f), secondaryFixedDim = accent.to(text, .3f),
            onSecondaryFixed = deep, onSecondaryFixedVariant = base,
            tertiaryFixed = accent.to(text, .7f), tertiaryFixedDim = accent.to(text, .55f),
            onTertiaryFixed = deep, onTertiaryFixedVariant = base,
        )
    }
}

class ReadColors(val badge: Color, val mark: Color)

/** The read badge is fixed, so that no theme can make it look like plain marks. */
fun readColors(dark: Boolean) =
    if (dark) ReadColors(Color(0xFF33B5FF), Color(0xFF00131F)) else ReadColors(Color(0xFF0057D9), Color.White)

/** The last look, for the moments before the app's data is open. */
class LastLook(context: Context) {
    private val saved = context.applicationContext.getSharedPreferences("arqs-chat-look", Context.MODE_PRIVATE)
    val appearance get() = Appearance.entries.find { it.name == saved.getString("appearance", null) } ?: Appearance.System
    val theme: Int? get() = if (saved.getBoolean("phone", false)) null else saved.getInt("theme", DEFAULT_THEME)

    fun keep(appearance: Appearance, theme: Int?) = saved.edit {
        putString("appearance", appearance.name).putBoolean("phone", theme == null).putInt("theme", theme ?: DEFAULT_THEME)
    }
}

/** The colors that Android itself fills the screen with while the app starts. */
@StyleRes
fun startTheme(appearance: Appearance, palette: Palette?): Int = when (palette?.name) {
    null -> when (appearance) {
        Appearance.System -> R.style.Start_Phone
        Appearance.Light -> R.style.Start_Phone_Light
        Appearance.Dark -> R.style.Start_Phone_Dark
    }
    "Plum" -> when (appearance) {
        Appearance.System -> R.style.Start_Plum
        Appearance.Light -> R.style.Start_Plum_Light
        Appearance.Dark -> R.style.Start_Plum_Dark
    }
    "Blue" -> when (appearance) {
        Appearance.System -> R.style.Start_Blue
        Appearance.Light -> R.style.Start_Blue_Light
        Appearance.Dark -> R.style.Start_Blue_Dark
    }
    "Amber" -> when (appearance) {
        Appearance.System -> R.style.Start_Amber
        Appearance.Light -> R.style.Start_Amber_Light
        Appearance.Dark -> R.style.Start_Amber_Dark
    }
    else -> when (appearance) {
        Appearance.System -> R.style.Start_Forest
        Appearance.Light -> R.style.Start_Forest_Light
        Appearance.Dark -> R.style.Start_Forest_Dark
    }
}

/** [theme] is the saved choice. [loaded] is false while it is only the [LastLook]. */
@Composable
fun ChatTheme(appearance: Appearance, theme: Int?, loaded: Boolean = true, content: @Composable () -> Unit) {
    val dark = when (appearance) {
        Appearance.System -> isSystemInDarkTheme()
        Appearance.Dark -> true
        Appearance.Light -> false
    }
    val context = LocalContext.current
    val palette = palette(theme)
    val scheme = remember(palette, dark, context) {
        when {
            palette != null -> colors(palette, dark)
            dark -> dynamicDarkColorScheme(context)
            else -> dynamicLightColorScheme(context)
        }
    }
    // The app's theme can differ from the system's, so the bar icons follow the app's, and so does what shows
    // behind the app when the keyboard or a turn of the phone uncovers it.
    val view = LocalView.current
    SideEffect {
        (view.context as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !dark
        }
    }
    LaunchedEffect(view) {
        // Android otherwise lays white or grey behind the navigation buttons.
        (view.context as? Activity)?.window?.let { window ->
            if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            @Suppress("DEPRECATION")
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
    }
    LaunchedEffect(scheme) { (view.context as? Activity)?.window?.setBackgroundDrawable(scheme.background.toArgb().toDrawable()) }
    if (loaded) LaunchedEffect(appearance, theme) {
        LastLook(context).keep(appearance, theme)
        if (Build.VERSION.SDK_INT >= 31) (view.context as? Activity)?.splashScreen?.setSplashScreenTheme(startTheme(appearance, palette))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
