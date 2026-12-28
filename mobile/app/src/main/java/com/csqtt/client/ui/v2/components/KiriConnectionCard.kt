package com.csqtt.client.ui.v2.components

import com.csqtt.client.ui.v2.design.portraitFilter
import com.csqtt.client.ui.v2.design.Emphasis
import com.csqtt.client.ui.v2.design.V2Shapes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import kotlin.math.roundToInt

/** A single action for all three transports. Never drive the portrait from a click or elapsed time. */
@Composable
internal fun KiriConnectionCard(route: String, state: String, detail: String, action: String,
                                confirmed: Boolean, pending: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val motion = LocalConnectionMotion.current?.takeIf { it.confirmed == confirmed }
        ?: rememberConnectionMotion(confirmed)
    V2Card(contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(route, color = c.primary, style = MaterialTheme.typography.labelLarge)
            Text(state, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                color = c.onSurface)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            Column(
                Modifier.align(Alignment.CenterHorizontally)
                    .clip(V2Shapes.Row)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = action) {
                        motion.requestStop()
                        onClick()
                    }
                    .semantics { stateDescription = state }
                    .testTag("kiri_link")
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val frame = motion.frame
                Box(Modifier.size(122.dp).testTag("kiri_portrait")
                    .border(Emphasis.Focus, lerp(c.outlineVariant, c.primary, frame / 24f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Portrait(frame, Modifier.fillMaxSize().padding(5.dp).clip(CircleShape))
                    if (pending && !confirmed && frame == 0) CircularProgressIndicator(modifier = Modifier.fillMaxSize(), color = c.primary,
                        strokeWidth = 2.dp)
                }
                Text(action, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.background(if (enabled) c.primary else c.surfaceVariant, CircleShape)
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    color = if (enabled) c.onPrimary else c.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun Portrait(frame: Int, modifier: Modifier) {
    // The first half of the owner's GIF is the complete idle→smile movement.
    // 5×5 frames, row-major. The actual texture/expressions are not redrawn.
    val sheet = ImageBitmap.imageResource(R.drawable.kiri_expression)
    val filter = portraitFilter()
    Canvas(modifier) {
        val tile = sheet.width / 5
        drawImage(sheet, colorFilter = filter, srcOffset = IntOffset(frame % 5 * tile, frame / 5 * tile), srcSize = IntSize(tile, tile),
            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Low)
    }
}
