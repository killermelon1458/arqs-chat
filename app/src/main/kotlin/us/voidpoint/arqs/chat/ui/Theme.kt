package us.voidpoint.arqs.chat.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import us.voidpoint.arqs.chat.contract.Appearance

/** Named so that the choice is readable without seeing the color. */
val ACCENTS = listOf("Default" to null, "Teal" to 0xFF00695C.toInt(), "Violet" to 0xFF6750A4.toInt(),
    "Blue" to 0xFF1E5AA8.toInt(), "Amber" to 0xFF8A5100.toInt())

class ReadColors(val badge: Color, val mark: Color)

/** The read badge is fixed, so that no dynamic or accent color can make it look like plain marks. */
fun readColors(dark: Boolean) =
    if (dark) ReadColors(Color(0xFF33B5FF), Color(0xFF00131F)) else ReadColors(Color(0xFF0057D9), Color.White)

@Composable
fun ChatTheme(appearance: Appearance, accent: Int?, content: @Composable () -> Unit) {
    val dark = when (appearance) {
        Appearance.System -> isSystemInDarkTheme()
        Appearance.Dark -> true
        Appearance.Light -> false
    }
    // The app's theme can differ from the system's, so the bar icons follow the app's.
    val view = LocalView.current
    SideEffect {
        (view.context as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !dark
        }
    }
    val context = LocalContext.current
    val base = when {
        accent == null && Build.VERSION.SDK_INT >= 31 ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    val scheme = accent?.let {
        val seed = Color(it)
        val primary = if (dark) Color(seed.red + (1 - seed.red) * .55f, seed.green + (1 - seed.green) * .55f,
            seed.blue + (1 - seed.blue) * .55f) else seed
        val on = if (primary.luminance() > .35f) Color.Black else Color.White
        base.copy(primary = primary, onPrimary = on)
    } ?: base
    MaterialTheme(colorScheme = scheme, content = content)
}
