package com.csqtt.client.ui.v2.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.v2.design.*

@Composable
internal fun ChoiceMenu(
    expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = V2Theme.colors
    val surfaces = V2Theme.surfaces
    DropdownMenu(
        expanded, onDismissRequest, modifier, offset = DpOffset(0.dp, 6.dp),
        shape = V2Shapes.Card,
        containerColor = colors.surfaceElevated.copy(alpha = if (surfaces.glass) Emphasis.Strong else 1f),
        tonalElevation = 0.dp, shadowElevation = surfaces.elevation,
        border = surfaces.border ?: BorderStroke(Emphasis.Hairline, colors.borderSubtle),
        content = content,
    )
}

@Composable
internal fun <T> ChoiceList(
    items: List<T>, selected: T, title: @Composable (T) -> String, icon: ((T) -> ImageVector)? = null,
    active: T? = null, onSelect: (T) -> Unit,
) {
    val colors = V2Theme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { item ->
            val chosen = selected == item
            val ink = if (chosen) colors.accent else colors.textPrimary
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(V2Shapes.Row)
                    .background(if (chosen) colors.accentSoft else Color.Transparent)
                    .selectable(chosen, role = Role.RadioButton) { onSelect(item) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (icon != null) Icon(icon(item), null, Modifier.size(20.dp), tint = ink)
                Text(title(item), Modifier.weight(1f), color = ink, style = MaterialTheme.typography.titleSmall)
                if (active == item) Text("Активен", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                if (chosen) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp), tint = ink)
            }
        }
    }
}
