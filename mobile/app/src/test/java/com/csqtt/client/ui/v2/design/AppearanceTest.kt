package com.csqtt.client.ui.v2.design

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.*
import org.junit.Test

class AppearanceTest {
    @Test fun oldNamesFallbackIndependently() {
        assertEquals(Appearance(), Appearance.read("bad", "focsq", "Flat"))
        for (old in listOf("Terminal", "TUI", "Neo-Brutalism", null)) {
            assertEquals(Appearance(Brightness.AMOLED, Palette.ROSE), Appearance.read("amoled", "rose", old))
        }
        assertEquals(3, SurfaceStyle.entries.size)
    }

    @Test fun allCombinationsHaveReadableRoles() {
        for (mode in Brightness.entries) for (palette in Palette.entries) for (style in SurfaceStyle.entries) {
            val choice = Appearance(mode, palette, style)
            for (system in listOf(false, true)) {
                val samples = if (palette == Palette.MONET)
                    listOf(null, Color.Black, Color.White, Color.Gray, Color.Yellow, Color.Blue) else listOf(null)
                for (seed in samples) {
                    val c = resolveColors(choice, system, seed?.let { lightColorScheme(primary = it) })
                    val tokens = SurfaceTokens(choice, c)
                    fun checkText(ink: Color, base: Color) {
                        val ratio = contrastRatio(ink, base)
                        assertTrue("$choice $seed: $ink on $base = $ratio", ratio >= 4.5f)
                    }
                    assertEquals(mode.dark(system), c.dark)
                    if (!c.dark) assertEquals(Color.White, c.canvas)
                    if (mode == Brightness.AMOLED) {
                        assertEquals(Color.Black, c.canvas)
                        assertEquals(Color(0xFF0B0B0D), c.surface)
                        assertEquals(Color(0xFF141418), c.field)
                        assertNotNull(tokens.border)
                    }
                    if (palette == Palette.MONET && seed == null) {
                        assertEquals(resolveColors(choice.copy(palette = Palette.LILAC), system).accent, c.accent)
                    }
                    for (bg in listOf(c.canvas, c.surface, c.surfaceElevated, c.field, c.accentSoft,
                        tokens.card.compositeOver(c.canvas), tokens.card.compositeOver(c.field))) {
                        for (fg in listOf(c.textPrimary, c.textSecondary, c.accent, c.error, c.warning, c.success))
                            checkText(fg, bg)
                    }
                    checkText(c.onAccent, c.accent)
                    checkText(c.scheme.onError, c.error)
                    checkText(c.scheme.onPrimaryContainer, c.scheme.primaryContainer)
                    for (tag in listOf(c.errorTag, c.successTag, c.infoTag, c.warningTag)) checkText(tag.text, tag.background)
                }
            }
        }
    }
}
