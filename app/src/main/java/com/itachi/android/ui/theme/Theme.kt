package com.itachi.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object ItachiColors {
    val Obsidian = Color(0xFF040914)
    val GlassSurface = Color(0xFF0A1628)
    val GlassCard = Color(0xFF0F213B)
    val GlassBorder = Color(0x442494FF)
    val Cyan = Color(0xFF2494FF)
    val CyanBright = Color(0xFF7AD3FF)
    val DeepGold = Color(0xFFFFA326)
    val GoldSoft = Color(0xFFFFD180)
    val IceText = Color(0xFFEBF5FF)
    val MutedText = Color(0xFF8AA4C2)
    val AlertRed = Color(0xFFFF4D5A)
    val GoodGreen = Color(0xFF39D98A)
}

private val CockpitColorScheme = darkColorScheme(
    primary = ItachiColors.Cyan,
    onPrimary = ItachiColors.Obsidian,
    secondary = ItachiColors.DeepGold,
    onSecondary = ItachiColors.Obsidian,
    background = ItachiColors.Obsidian,
    onBackground = ItachiColors.IceText,
    surface = ItachiColors.GlassSurface,
    onSurface = ItachiColors.IceText,
    surfaceVariant = ItachiColors.GlassCard,
    onSurfaceVariant = ItachiColors.MutedText,
    error = ItachiColors.AlertRed,
    onError = Color.White
)

@Composable
fun ItachiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CockpitColorScheme,
        content = content
    )
}
