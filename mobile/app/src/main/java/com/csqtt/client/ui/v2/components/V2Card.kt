package com.csqtt.client.ui.v2.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.v2.design.V2Shapes
import com.csqtt.client.ui.v2.design.V2Theme

@Composable
fun V2Card(
    modifier: Modifier = Modifier,
    color: Color = V2Theme.surfaces.card,
    contentColor: Color = V2Theme.colors.textPrimary,
    shape: Shape = V2Shapes.Card,
    borderColor: Color? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    contentModifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        onClick = onClick,
                    )
                } else Modifier
            ),
        shape = shape,
        color = color,
        contentColor = contentColor,
        border = borderColor?.let { BorderStroke(androidx.compose.ui.unit.Dp.Hairline, it) } ?: V2Theme.surfaces.border,
        tonalElevation = 0.dp,
        shadowElevation = V2Theme.surfaces.elevation,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(V2Theme.surfaces.sheen?.let { Modifier.background(it) } ?: Modifier)
                .then(contentModifier)
                .padding(contentPadding),
            content = content,
        )
    }
}
