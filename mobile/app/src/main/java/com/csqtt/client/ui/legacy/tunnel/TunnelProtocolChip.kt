package com.csqtt.client.ui.legacy

import com.csqtt.client.ui.v2.design.Emphasis
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.legacy.design.CsqttShapes

@Composable
internal fun ProtocolChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    centerText: Boolean = false,
    onClick: () -> Unit,
) {
    FilterChip(
        modifier = modifier,
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = {
            Text(
                text = label,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                textAlign = if (centerText) TextAlign.Center else null,
                modifier = if (centerText) Modifier.fillMaxWidth() else Modifier,
            )
        },
        shape = CsqttShapes.Pill,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            labelColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = Emphasis.Disabled),
            disabledSelectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = Emphasis.Disabled),
            disabledLabelColor = if (isError) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.Disabled)
            },
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            borderColor = MaterialTheme.colorScheme.outline.copy(alpha = Emphasis.Disabled),
            selectedBorderColor = MaterialTheme.colorScheme.primary,
            disabledBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = Emphasis.Subtle),
            disabledSelectedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = Emphasis.Disabled),
        ),
    )
}
