package com.csqtt.client.ui.v2.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import kotlin.math.cos
import kotlin.math.sin

// The same luminance-preserving hue rotation as CSS hue-rotate. Grays stay neutral.
@Composable
internal fun portraitFilter(): ColorFilter? {
    val degrees = V2Theme.appearance.palette.portraitHue
    return remember(degrees) {
        if (degrees == 0f) return@remember null
        val radians = degrees * Math.PI / 180
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
            .213f+.787f*c-.213f*s, .715f-.715f*c-.715f*s, .072f-.072f*c+.928f*s, 0f, 0f,
            .213f-.213f*c+.143f*s, .715f+.285f*c+.140f*s, .072f-.072f*c-.283f*s, 0f, 0f,
            .213f-.213f*c-.787f*s, .715f-.715f*c+.715f*s, .072f+.928f*c+.072f*s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )))
    }
}
