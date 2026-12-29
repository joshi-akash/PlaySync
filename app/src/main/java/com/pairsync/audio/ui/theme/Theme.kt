package com.pairsync.audio.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0B0F17)
val CardDark = Color(0xFF141B29)
val CardElevated = Color(0xFF1C2538)
val AccentTeal = Color(0xFF2DD4BF)
val AccentSky = Color(0xFF38BDF8)
val AccentAmber = Color(0xFFFBBF24)
val AccentRed = Color(0xFFF87171)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)
val BorderSubtle = Color(0xFF243047)

private val PairSyncColorScheme = darkColorScheme(
    primary = AccentTeal,
    onPrimary = Color(0xFF06201D),
    secondary = AccentSky,
    onSecondary = Color(0xFF061B29),
    background = BgDark,
    onBackground = TextPrimary,
    surface = CardDark,
    onSurface = TextPrimary,
    surfaceVariant = CardElevated,
    onSurfaceVariant = TextSecondary,
    error = AccentRed,
    outline = BorderSubtle,
)

@Composable
fun PairSyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PairSyncColorScheme,
        content = content,
    )
}
