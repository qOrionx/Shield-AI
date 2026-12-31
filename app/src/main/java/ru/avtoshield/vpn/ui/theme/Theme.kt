package ru.avtoshield.vpn.ui.theme

import android.app.UiModeManager
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import ru.avtoshield.vpn.model.ThemeChoice

/** Accents of the light palette are darker: they are also the colours of small text on white. */
class Palette(
    val dark: Boolean,
    val ground: Color, val panel: Color, val panelHigh: Color, val line: Color,
    val emerald: Color, val emeraldSoft: Color, val amber: Color, val amberSoft: Color,
    val indigo: Color, val indigoSoft: Color, val rose: Color, val roseSoft: Color,
    val text: Color, val textSoft: Color, val onEmerald: Color,
    /** The face on the first screen is large, it stays bright in both palettes. */
    val faceCalm: Color, val faceGood: Color, val faceWorried: Color, val faceBad: Color, val shine: Color, val snow: Color
)

private val Night = Palette(
    dark = true,
    ground = Color(0xFF090F13), panel = Color(0xFF111C22), panelHigh = Color(0xFF1A2A32), line = Color(0xFF1E2D35),
    emerald = Color(0xFF57E6C1), emeraldSoft = Color(0xFF103D37), amber = Color(0xFFFFCA78), amberSoft = Color(0xFF48321D),
    indigo = Color(0xFFAAB9FF), indigoSoft = Color(0xFF252F54), rose = Color(0xFFFF8594), roseSoft = Color(0xFF4C0519),
    text = Color(0xFFF1F5F9), textSoft = Color(0xFFA6BAC4), onEmerald = Color(0xFF06231D),
    faceCalm = Color(0xFFAAB9FF), faceGood = Color(0xFF57E6C1), faceWorried = Color(0xFFFFCA78), faceBad = Color(0xFFFF8594),
    shine = Color.White, snow = Color(0xFFDCEFFF)
)

private val Day = Palette(
    dark = false,
    ground = Color(0xFFF1F5F7), panel = Color.White, panelHigh = Color(0xFFE6EDF0), line = Color(0xFFE1E8EC),
    emerald = Color(0xFF00775F), emeraldSoft = Color(0xFFCFF3E8), amber = Color(0xFF8A5200), amberSoft = Color(0xFFFFE8C4),
    indigo = Color(0xFF4253C5), indigoSoft = Color(0xFFE1E6FF), rose = Color(0xFFC02B48), roseSoft = Color(0xFFFFE0E5),
    text = Color(0xFF0E1B21), textSoft = Color(0xFF51656E), onEmerald = Color.White,
    faceCalm = Color(0xFF7183EE), faceGood = Color(0xFF12B38E), faceWorried = Color(0xFFEB9A1F), faceBad = Color(0xFFE64560),
    shine = Color(0xFFBDF5E5), snow = Color(0xFFA9C2D4)
)

var palette by mutableStateOf(Night)
    private set

val Ground get() = palette.ground
val Panel get() = palette.panel
val PanelHigh get() = palette.panelHigh
val Line get() = palette.line
val Emerald get() = palette.emerald
val EmeraldSoft get() = palette.emeraldSoft
val OnEmerald get() = palette.onEmerald
val Amber get() = palette.amber
val AmberSoft get() = palette.amberSoft
val Indigo get() = palette.indigo
val IndigoSoft get() = palette.indigoSoft
val Rose get() = palette.rose
val RoseSoft get() = palette.roseSoft
val TextPrimary get() = palette.text
val TextSecondary get() = palette.textSoft

private fun scheme(p: Palette) = (if (p.dark) darkColorScheme() else lightColorScheme()).copy(
    primary = p.emerald, onPrimary = p.onEmerald, primaryContainer = p.emeraldSoft, onPrimaryContainer = p.emerald,
    secondary = p.indigo, onSecondary = p.panel, secondaryContainer = p.emeraldSoft, onSecondaryContainer = p.emerald,
    tertiary = p.amber, onTertiary = p.panel, tertiaryContainer = p.amberSoft, onTertiaryContainer = p.amber,
    error = p.rose, onError = p.panel, errorContainer = p.roseSoft, onErrorContainer = p.rose,
    background = p.ground, onBackground = p.text, surface = p.panel, onSurface = p.text,
    surfaceVariant = p.panelHigh, onSurfaceVariant = p.textSoft,
    surfaceContainerLowest = p.ground, surfaceContainerLow = p.panel, surfaceContainer = p.panel,
    surfaceContainerHigh = p.panel, surfaceContainerHighest = p.panelHigh,
    outlineVariant = p.line, outline = p.textSoft
)

/** The spacing of the library is made for small Latin letters, Russian words fall apart with it. */
private val Letters = Typography().run {
    fun TextStyle.tight() = copy(letterSpacing = 0.sp)
    copy(bodyLarge = bodyLarge.tight(), bodyMedium = bodyMedium.tight(), bodySmall = bodySmall.tight(),
        labelLarge = labelLarge.tight(), labelMedium = labelMedium.tight(), titleMedium = titleMedium.tight())
}

@Composable
fun AvtoShieldTheme(choice: ThemeChoice = ThemeChoice.DARK, content: @Composable () -> Unit) {
    val dark = when (choice) {
        ThemeChoice.DARK -> true
        ThemeChoice.LIGHT -> false
        ThemeChoice.SYSTEM -> isSystemInDarkTheme()
    }
    val chosen = if (dark) Night else Day
    if (palette !== chosen) palette = chosen
    val activity = LocalActivity.current
    LaunchedEffect(choice) {
        // The system then opens the application in the right colours, before the first frame of ours.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) activity?.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(
            when (choice) {
                ThemeChoice.DARK -> UiModeManager.MODE_NIGHT_YES
                ThemeChoice.LIGHT -> UiModeManager.MODE_NIGHT_NO
                ThemeChoice.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            }
        )
    }
    SideEffect {
        val window = activity?.window ?: return@SideEffect
        window.setBackgroundDrawable(chosen.ground.toArgb().toDrawable())
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = chosen.ground.toArgb()
            window.navigationBarColor = chosen.ground.toArgb()
        }
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(colorScheme = scheme(chosen), typography = Letters, content = content)
}
