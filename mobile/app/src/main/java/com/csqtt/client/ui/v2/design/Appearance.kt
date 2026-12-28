package com.csqtt.client.ui.v2.design

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

enum class Brightness(val title: String) {
    SYSTEM("Системная"), LIGHT("Светлая"), DARK("Тёмная"), AMOLED("AMOLED");

    fun dark(systemDark: Boolean) = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK, AMOLED -> true
    }
}

enum class Palette(val title: String, val light: Color, val dark: Color, val portraitHue: Float) {
    MONET("Системная · Monet", Color.Unspecified, Color.Unspecified, 0f),
    LILAC("Сирень", Color(0xFF604198), Color(0xFFD1B7FA), -49f),
    ROSE("Роза", Color(0xFF953960), Color(0xFFF4ADC9), 0f),
    MINT("Шалфей", Color(0xFF196451), Color(0xFF94D8BE), -158f),
    BLUE("Василёк", Color(0xFF325794), Color(0xFFAFCAFF), -92f);
}

enum class SurfaceStyle(val title: String) {
    MATERIAL("Material 3"), GLASS("Liquid Glass"), SOFT("Soft Minimal")
}

@Immutable
data class Appearance(
    val mode: Brightness = Brightness.SYSTEM,
    val palette: Palette = Palette.LILAC,
    val style: SurfaceStyle = SurfaceStyle.MATERIAL,
) {
    companion object {
        // Validate each axis independently, including imports from older versions.
        fun read(mode: String?, palette: String?, style: String?) = Appearance(
            Brightness.entries.find { it.name.equals(mode, true) } ?: Brightness.SYSTEM,
            Palette.entries.find { it.name.equals(palette, true) } ?: Palette.LILAC,
            SurfaceStyle.entries.find { it.name.equals(style, true) } ?: SurfaceStyle.MATERIAL,
        )
    }
}
