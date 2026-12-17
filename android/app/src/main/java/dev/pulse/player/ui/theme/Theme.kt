package dev.pulse.player.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Accent = Color(0xFF9D8CFF)
val Accent2 = Color(0xFF5CDCD1)
val Bg = Color(0xFF0B0B0F)
val Surface1 = Color(0xFF15151C)
val Surface2 = Color(0xFF1E1E27)
val TextDim = Color(0xFF8A8A99)

private val scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF14102E),
    background = Bg,
    onBackground = Color.White,
    surface = Bg,
    onSurface = Color.White,
    surfaceVariant = Surface1,
    onSurfaceVariant = TextDim,
    surfaceContainer = Surface1,
    surfaceContainerHigh = Surface2,
    surfaceContainerLow = Surface1,
    secondaryContainer = Surface2,
    error = Color(0xFFFF6B7A),
)

private val type = Typography(
    displaySmall = TextStyle(fontSize = 34.sp, fontWeight = FontWeight.Black, letterSpacing = (-1).sp),
    headlineSmall = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun PulseTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
