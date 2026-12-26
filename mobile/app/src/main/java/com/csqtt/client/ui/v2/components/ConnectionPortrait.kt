package com.csqtt.client.ui.v2.components

import com.csqtt.client.direct.Stage

// TunnelManager.running alone means a process exists, not that it can carry traffic.
internal fun vkConfirmed(running: Boolean, starting: Boolean, stopping: Boolean, paused: Boolean,
                         waitingForNetwork: Boolean, vpnReady: Boolean, workers: Int, delivered: Boolean): Boolean =
    running && !starting && !stopping && !paused && !waitingForNetwork && vpnReady && workers > 0 && delivered

internal fun directConfirmed(stage: Stage, requested: Boolean): Boolean = !requested && stage == Stage.ONLINE
