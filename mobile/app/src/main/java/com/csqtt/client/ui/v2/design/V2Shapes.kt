package com.csqtt.client.ui.v2.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Immutable
class SurfaceTokens(choice: Appearance, colors: V2Colors) {
    val cornerRadius = when (choice.style) {
        SurfaceStyle.MATERIAL -> 20.dp
        SurfaceStyle.GLASS -> 24.dp
        SurfaceStyle.SOFT -> 12.dp
    }
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(cornerRadius * .4f),
        small = RoundedCornerShape(cornerRadius * .55f),
        medium = RoundedCornerShape(cornerRadius * .75f),
        large = RoundedCornerShape(cornerRadius),
        extraLarge = RoundedCornerShape(cornerRadius + 6.dp),
    )
    val sheet = RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius)
    val glass = choice.style == SurfaceStyle.GLASS
    // A Compose blur of this layer would blur the text, not the backdrop.
    // Within one Android window use a translucent frosted sheet instead.
    val card = colors.bottomSurface.copy(alpha = if (glass) .9f else 1f)
    val border = when {
        glass -> BorderStroke(Dp.Hairline, Brush.linearGradient(listOf(
            colors.highlight, colors.borderSubtle, colors.highlight.copy(alpha = .08f), colors.borderSubtle
        )))
        choice.mode == Brightness.AMOLED || choice.style == SurfaceStyle.SOFT ->
            BorderStroke(Dp.Hairline, colors.borderSubtle)
        else -> null
    }
    val elevation = if (choice.mode == Brightness.AMOLED) 0.dp else when (choice.style) {
        SurfaceStyle.GLASS -> 3.dp
        SurfaceStyle.SOFT -> 1.dp
        SurfaceStyle.MATERIAL -> 0.dp
    }
    val sheen = if (glass) Brush.linearGradient(listOf(
        colors.accent.copy(alpha = if (choice.mode == Brightness.AMOLED) .022f else .06f),
        Color.Transparent, colors.highlight.copy(alpha = .012f)
    )) else null
}

object V2Shapes {
    private val shapes @Composable get() = V2Theme.surfaces.shapes
    val Small @Composable get() = shapes.extraSmall
    val Field @Composable get() = shapes.small
    val Row @Composable get() = shapes.medium
    val Card @Composable get() = shapes.large
    val Hero @Composable get() = shapes.large
    val Dialog @Composable get() = shapes.extraLarge
    val Sheet @Composable get() = V2Theme.surfaces.sheet
    val Pill = CircleShape
    val Indicator = RoundedCornerShape(2.dp)
}

object Emphasis {
    const val Tint = .12f
    const val Subtle = .26f
    const val Disabled = .46f
    const val Secondary = .84f
    const val Strong = .95f
    val Hairline = Dp.Hairline
    val Focus = 3.dp
}
