@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")

package com.csqtt.client.ui.v2.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Suppress("UNUSED_PARAMETER", "DEPRECATION")
@Composable
fun CsqttV2Theme(
    darkTheme: Boolean = true,
    themePalette: String? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val palette = remember(context, configuration) {
        (if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context)
        else darkColorScheme(primary = Color(0xFFA8D6C3), onPrimary = Color(0xFF103828),
            primaryContainer = Color(0xFF29483B), onPrimaryContainer = Color(0xFFCCEFDC)))
            .copy(background = Color.Black, surface = Color(0xFF111312),
                surfaceContainerLowest = Color.Black, surfaceTint = Color.Transparent)
    }
    val colors = remember(palette) {
        with(palette) {
            V2DarkColors.copy(background = Color.Black, surface = surface, field = surfaceContainerHigh,
                surfaceElevated = surfaceContainerHigh, bottomSurface = surfaceContainerLow,
                textPrimary = onSurface, textSecondary = onSurfaceVariant, textMuted = onSurfaceVariant,
                outline = outlineVariant, accent = primary, onAccent = onPrimary, accentSoft = primaryContainer,
                hero = primaryContainer, onHero = onPrimaryContainer, heroRow = surfaceContainerHigh,
                contrast = primary, onContrast = onPrimary, terminal = Color.Black, terminalText = onSurface,
                terminalMuted = onSurfaceVariant, version = secondary, navSelected = secondaryContainer,
                flower = primary, error = error)
        }
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        val window = context.findActivity()?.window
        SideEffect {
            if (window != null) {
                window.statusBarColor = Color.Transparent.toArgb()
                window.navigationBarColor = Color.Black.toArgb()
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
                if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            }
        }
    }
    CompositionLocalProvider(LocalV2Colors provides colors,
        androidx.compose.material3.LocalContentColor provides palette.onSurface) {
        MaterialTheme(colorScheme = palette, typography = V2Typography, shapes = V2MaterialShapes, content = content)
    }
}
