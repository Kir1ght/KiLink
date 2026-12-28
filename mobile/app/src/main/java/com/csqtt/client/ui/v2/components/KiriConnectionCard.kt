package com.csqtt.client.ui.v2.components

import com.csqtt.client.ui.v2.design.portraitFilter
import com.csqtt.client.ui.v2.design.Emphasis
import com.csqtt.client.ui.v2.design.V2Shapes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.delay

/** A single action for all three transports. Never drive the portrait from a click or elapsed time. */
@Composable
internal fun KiriConnectionCard(route: String, state: String, detail: String, action: String,
                                confirmed: Boolean, pending: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    // A deliberate OFF animates only after the actual confirmed flag falls.
    // Unsolicited loss still clears the success artwork immediately.
    var manualStop by remember { mutableStateOf(false) }
    LaunchedEffect(confirmed, manualStop) {
        if (confirmed && manualStop) {
            delay(3000)
            manualStop = false // A stop request that never took effect must not mask a later failure.
        }
    }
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
                        manualStop = confirmed
                        onClick()
                    }
                    .semantics { stateDescription = state }
                    .testTag("kiri_link")
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // One timeline: a cell contains both expression and chroma; its index also drives the ring.
                val progress by animateFloatAsState(
                    targetValue = if (confirmed) 24f else 0f,
                    animationSpec = if (confirmed || manualStop) tween(durationMillis = 960, easing = LinearEasing) else snap(),
                    finishedListener = { if (it == 0f) manualStop = false },
                    label = "Confirmed connection portrait",
                )
                // Keep the emergency-loss path fail-closed; a deliberate click reverses the shared timeline.
                val frame = if (confirmed || manualStop) progress.roundToInt().coerceIn(0, 24) else 0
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
