package com.csqtt.client.ui.v2.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.TunnelManager
import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.Stage
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// TunnelManager.running alone means a process exists, not that it can carry traffic.
internal fun vkConfirmed(running: Boolean, starting: Boolean, stopping: Boolean, paused: Boolean,
                         waitingForNetwork: Boolean, vpnReady: Boolean, workers: Int, delivered: Boolean): Boolean =
    running && !starting && !stopping && !paused && !waitingForNetwork && vpnReady && workers > 0 && delivered

internal fun directConfirmed(stage: Stage, requested: Boolean): Boolean = !requested && stage == Stage.ONLINE

// Follow the real session even if the user browses a different mode or opens settings.
@Composable
internal fun sessionConfirmed(): Boolean {
    if (Direct.status.collectAsStateWithLifecycle().value.stage == Stage.ONLINE) return true
    with(TunnelManager) {
        return vkConfirmed(running.collectAsStateWithLifecycle().value, starting.collectAsStateWithLifecycle().value,
            stopping.collectAsStateWithLifecycle().value, autoPausedForWifi.collectAsStateWithLifecycle().value,
            waitingForNetwork.collectAsStateWithLifecycle().value, vpnReady.collectAsStateWithLifecycle().value,
            activeWorkers.collectAsStateWithLifecycle().value, trafficConfirmed.collectAsStateWithLifecycle().value)
    }
}

internal fun confirmedSnapshot(): Boolean = Direct.status.value.stage == Stage.ONLINE || with(TunnelManager) {
    vkConfirmed(running.value, starting.value, stopping.value, autoPausedForWifi.value,
        waitingForNetwork.value, vpnReady.value, activeWorkers.value, trafficConfirmed.value)
}

internal class ConnectionMotion(val confirmed: Boolean, val frame: Int, val requestStop: () -> Unit)
internal val LocalConnectionMotion = compositionLocalOf<ConnectionMotion?> { null }

@Composable
internal fun rememberConnectionMotion(confirmed: Boolean): ConnectionMotion {
    var manualStop by remember { mutableStateOf(false) }
    LaunchedEffect(confirmed, manualStop) {
        if (confirmed && manualStop) {
            delay(3000)
            manualStop = false // A failed stop request must not mask a later outage.
        }
    }
    val progress by animateFloatAsState(
        targetValue = if (confirmed) 24f else 0f,
        animationSpec = if (confirmed || manualStop) tween(960, easing = LinearEasing) else snap(),
        finishedListener = { if (it == 0f) manualStop = false },
        label = "Confirmed connection",
    )
    val frame = if (confirmed || manualStop) progress.roundToInt().coerceIn(0, 24) else 0
    return remember(confirmed, frame) { ConnectionMotion(confirmed, frame) { manualStop = confirmed } }
}
