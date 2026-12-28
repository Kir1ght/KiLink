@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")

package com.csqtt.client.ui.v2.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val LocalAppearance = staticCompositionLocalOf { Appearance() }
private val LocalColors = staticCompositionLocalOf { resolveColors(Appearance(), false) }
private val LocalSurfaces = staticCompositionLocalOf { SurfaceTokens(Appearance(), resolveColors(Appearance(), false)) }

object V2Theme {
    val colors: V2Colors @Composable @ReadOnlyComposable get() = LocalColors.current
    val surfaces: SurfaceTokens @Composable @ReadOnlyComposable get() = LocalSurfaces.current
    val appearance: Appearance @Composable @ReadOnlyComposable get() = LocalAppearance.current
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

internal fun Context.themeColors(choice: Appearance, systemDark: Boolean): V2Colors {
    val dynamic = if (choice.palette == Palette.MONET && Build.VERSION.SDK_INT >= 31) {
        runCatching {
            if (choice.mode.dark(systemDark)) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
        }.getOrNull()
    } else null
    return resolveColors(choice, systemDark, dynamic)
}

@Composable
fun CsqttV2Theme(choice: Appearance = Appearance(), content: @Composable () -> Unit) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val systemDark = isSystemInDarkTheme()
    val colors = remember(context, config, choice, systemDark) { context.themeColors(choice, systemDark) }
    val tokens = remember(choice, colors) { SurfaceTokens(choice, colors) }
    val view = LocalView.current
    if (!view.isInEditMode) {
        val window = context.activity()?.window
        SideEffect {
            if (window != null) {
                window.statusBarColor = Color.Transparent.toArgb()
                window.navigationBarColor = colors.canvas.toArgb()
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !colors.dark
                    isAppearanceLightNavigationBars = !colors.dark
                }
                if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            }
        }
    }
    CompositionLocalProvider(
        LocalAppearance provides choice, LocalColors provides colors, LocalSurfaces provides tokens,
        LocalContentColor provides colors.textPrimary,
    ) {
        MaterialTheme(colorScheme = colors.scheme, typography = V2Typography, shapes = tokens.shapes, content = content)
    }
}
