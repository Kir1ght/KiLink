package com.csqtt.client.ui.v2.screens.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.v2.components.Portrait
import com.csqtt.client.ui.v2.components.V2Card
import com.csqtt.client.ui.v2.design.*

@Composable
internal fun AppearancePanel(choice: Appearance, save: ((Appearance) -> Appearance) -> Unit) {
    val colors = V2Theme.colors
    Box(Modifier.fillMaxWidth().clip(V2Shapes.Card).background(colors.canvas).padding(10.dp)) {
        V2Card(contentPadding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Portrait(24, Modifier.size(52.dp).clip(V2Shapes.Pill))
                Column(Modifier.weight(1f)) {
                    Text("Пример", style = MaterialTheme.typography.titleMedium)
                    Text(choice.style.title, color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
                Text("Aa", Modifier.background(colors.accent, V2Shapes.Pill).padding(12.dp, 6.dp),
                    color = colors.onAccent, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    Picker("Яркость", Brightness.entries, choice.mode, { it.title }) { mode -> save { it.copy(mode = mode) } }
    Picker("Палитра", Palette.entries, choice.palette, { it.title }) { palette -> save { it.copy(palette = palette) } }
    Picker("Поверхности", SurfaceStyle.entries, choice.style, { it.title }) { style -> save { it.copy(style = style) } }
    if (choice.palette == Palette.MONET && Build.VERSION.SDK_INT < 31) {
        Text("Monet доступна с Android 12. Сейчас используется «Сирень».", color = colors.textSecondary)
    }
}

@Composable
private fun <T> Picker(label: String, items: List<T>, selected: T, title: (T) -> String, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val colors = V2Theme.colors
    Box {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(V2Shapes.Field)
            .clickable(role = Role.Button) { open = true }.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(title(selected), color = colors.accent, style = MaterialTheme.typography.labelLarge)
            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = colors.accent)
        }
        DropdownMenu(open, { open = false }, containerColor = colors.surfaceElevated,
            shadowElevation = V2Theme.surfaces.elevation, border = V2Theme.surfaces.border) {
            Column(Modifier.selectableGroup()) {
                for (value in items) {
                    Row(Modifier.fillMaxWidth().selectable(selected == value, role = Role.RadioButton) {
                        open = false
                        pick(value)
                    }.padding(horizontal = 16.dp).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected == value, onClick = null)
                        Text(title(value), color = colors.textPrimary)
                    }
                }
            }
        }
    }
}
