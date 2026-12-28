package com.csqtt.client.ui.v2.design

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

internal fun contrastRatio(a: Color, b: Color): Float {
    val x = a.luminance()
    val y = b.luminance()
    return (maxOf(x, y) + .05f) / (minOf(x, y) + .05f)
}

private fun Color.readableOn(base: Color, target: Color): Color {
    var result = this
    // Leave headroom for pressed state layers, tinted controls and nested sheets.
    while (contrastRatio(result, base) < 5f) {
        val next = lerp(result, target, .12f)
        if (next == result) return target
        result = next
    }
    return result
}

@Immutable
data class TagColors(val background: Color, val text: Color, val border: Color)

@Immutable
class V2Colors internal constructor(val scheme: ColorScheme, val dark: Boolean, val chroma: Float) {
    val canvas = scheme.background
    val surface = scheme.surface
    val surfaceElevated = scheme.surfaceContainerHigh
    val field = scheme.surfaceContainerHighest
    val borderSubtle = scheme.outlineVariant
    val accent = scheme.primary
    val onAccent = scheme.onPrimary
    val accentSoft = scheme.primaryContainer
    val textPrimary = scheme.onSurface
    val textSecondary = scheme.onSurfaceVariant
    val success = (if (dark) Color(0xFF98DDBB) else Color(0xFF145D45)).saturation(chroma)
    val warning = (if (dark) Color(0xFFF4C486) else Color(0xFF764400)).saturation(chroma)
    val error = scheme.error
    val scrim = Color.Black.copy(alpha = .59f)
    val imageBackdrop = Color.Black
    val onImage = Color.White
    val onImageShade = Color.Black.copy(alpha = .76f)
    val highlight = Color.White.copy(alpha = if (dark) .32f else .96f)
    val bottomSurface = scheme.surfaceContainerLow

    private fun tag(ink: Color) = TagColors(lerp(surface, ink, .065f), ink, lerp(surface, ink, .36f))
    val errorTag = tag(error)
    val successTag = tag(success)
    val infoTag = tag(accent)
    val warningTag = tag(warning)

    fun logInk(rgb: Int): Color = Color(rgb or 0xff000000.toInt()).saturation(chroma).readableOn(surface, textPrimary)
}

// Match the portrait's saturation without changing alpha or the geometry of surfaces.
private fun Color.saturation(amount: Float): Color {
    if (amount == 1f) return this
    val gray = red * .213f + green * .715f + blue * .072f
    return Color(gray + (red-gray)*amount, gray + (green-gray)*amount, gray + (blue-gray)*amount, alpha)
}

internal fun resolveColors(choice: Appearance, systemDark: Boolean, dynamic: ColorScheme? = null, progress: Float = 0f): V2Colors {
    val chroma = if (choice.palette == Palette.KIRI) progress.coerceIn(0f,1f) else 1f
    val dark = choice.mode.dark(systemDark)
    val oled = choice.mode == Brightness.AMOLED
    val minimal = choice.style == SurfaceStyle.SOFT
    val glass = choice.style == SurfaceStyle.GLASS
    val monet = dynamic?.takeIf { choice.palette == Palette.MONET && it.primary.alpha == 1f }
    val palette = if (choice.palette == Palette.MONET) Palette.LILAC else choice.palette
    val base = monet ?: if (dark) darkColorScheme() else lightColorScheme()
    val ink = if (dark) Color.White else Color(0xFF101016).saturation(chroma)
    val inverse = if (dark) Color(0xFF101016).saturation(chroma) else Color.White
    val well = if (dark) Color(0xFF3B3941) else Color(0xFFE0DFE5)
    val accent = (monet?.primary ?: if (dark) palette.dark else palette.light).saturation(chroma).readableOn(well, ink)
    val canvas = when {
        oled -> Color.Black
        !dark -> Color.White
        else -> Color(0xFF101014).saturation(chroma)
    }
    fun level(amoled: Long, night: Long, day: Long, tint: Float): Color {
        if (oled) return Color(amoled).saturation(chroma)
        val neutral = Color(if (dark) night else day).saturation(chroma)
        return if (minimal) neutral else lerp(neutral, accent, tint)
    }
    val low = level(0xFF0B0B0D, 0xFF19191D, 0xFFFBFBFC, .016f)
    val mid = level(0xFF0F0F12, 0xFF202024, 0xFFF6F6F8, .025f)
    val high = level(0xFF121216, 0xFF27272C, 0xFFF1F1F4, .035f)
    val field = level(0xFF141418, 0xFF303035, 0xFFEDEDF1, .04f)
    val soft = lerp(low, accent, if (dark) .13f else .095f)
    val secondary = (if (dark) Color(0xFFC1C0C9) else Color(0xFF51515C)).saturation(chroma).readableOn(well, ink)
    val content = if (glass) ink else (if (dark) Color(0xFFF6F5FA) else Color(0xFF1A1921)).saturation(chroma)
    val error = (if (dark) Color(0xFFFFB5B4) else Color(0xFF942235)).saturation(chroma)
    return V2Colors(base.copy(
        background = canvas, onBackground = content, surface = low, onSurface = content,
        surfaceContainerLowest = canvas, surfaceContainerLow = low, surfaceContainer = mid,
        surfaceContainerHigh = high, surfaceContainerHighest = field, surfaceVariant = field,
        surfaceDim = mid, surfaceBright = high, onSurfaceVariant = secondary, surfaceTint = Color.Transparent,
        primary = accent, onPrimary = inverse, primaryContainer = soft, onPrimaryContainer = accent,
        secondary = monet?.secondary?.readableOn(well, ink) ?: accent, onSecondary = inverse,
        secondaryContainer = soft, onSecondaryContainer = accent,
        tertiary = monet?.tertiary?.readableOn(well, ink) ?: accent, onTertiary = inverse,
        tertiaryContainer = soft, onTertiaryContainer = content, error = error, onError = inverse,
        errorContainer = lerp(low, error, .09f), onErrorContainer = error,
        outline = secondary, outlineVariant = lerp(low, ink, if (oled) .19f else .16f),
        inverseSurface = ink, inverseOnSurface = inverse, inversePrimary = inverse,
    ), dark, chroma)
}
