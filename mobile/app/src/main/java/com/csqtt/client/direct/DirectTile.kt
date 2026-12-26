package com.csqtt.client.direct

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.csqtt.client.MainActivity
import com.csqtt.client.QuickToggleTileService
import com.csqtt.client.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

internal enum class QuickTile(val mode: Mode, val service: Class<out TileService>, val title: Int, val icon: Int) {
    VK(Mode.VK, QuickToggleTileService::class.java, R.string.qs_vk, R.drawable.ic_c_logo),
    MANUAL(Mode.MANUAL, DirectTile::class.java, R.string.qs_manual, R.drawable.ic_xray_vpn),
    AUTO(Mode.AUTO, AutoTile::class.java, R.string.qs_auto, R.drawable.ic_qs_auto);

    fun status(backend: Mode, status: Status) = if (mode == backend) status else Status()
}

internal val Mode.quickTile get() = QuickTile.entries.first { it.mode == this }

internal enum class TileAction { OPEN, STOP, START }

internal fun xrayTileAction(target: Mode, backend: Mode, status: Status, busy: Boolean) = when {
    busy -> TileAction.OPEN
    !status.active -> TileAction.START
    target == backend -> TileAction.STOP
    else -> TileAction.OPEN
}

internal class DirectTile : XrayTile(QuickTile.MANUAL)
internal class AutoTile : XrayTile(QuickTile.AUTO)

internal abstract class XrayTile(private val tile: QuickTile) : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var listen: Job? = null
    override fun onStartListening() {
        super.onStartListening()
        listen?.cancel()
        listen = scope.launch {
            combine(Direct.backend, Direct.status) { backend, status -> tile.status(backend,status) }.collect { status ->
                runCatching {
                    qsTile?.apply {
                        label = getString(tile.title)
                        icon = Icon.createWithResource(this@XrayTile,tile.icon)
                        state = if (status.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                        if (Build.VERSION.SDK_INT >= 29) subtitle = getString(status.caption)
                        updateTile()
                    }
                }
            }
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        when (action()) {
            TileAction.OPEN -> open()
            TileAction.STOP -> Direct.stop(this)
            TileAction.START -> {
                val generation = SessionSwitch.generation
                scope.launch {
                    Direct.catalog.ready.await()
                    // A delayed start must never turn into a stop or replace a newer request.
                    if (generation != SessionSwitch.generation || action() != TileAction.START) return@launch
                    if (Direct.available(tile.mode).isEmpty() || android.net.VpnService.prepare(this@XrayTile) != null) open()
                    else SessionSwitch.request(this@XrayTile,tile.mode) {
                        !Direct.active && !Direct.vkActive
                    }
                }
            }
        }
    }

    private fun action() = xrayTileAction(tile.mode, Direct.backend.value, Direct.status.value,
        Direct.vkActive || SessionSwitch.pending.value != null || SessionSwitch.askConsent.value != null)

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val i = Intent(this,MainActivity::class.java).setAction(Direct.OPEN_TILE)
            .putExtra(Direct.TILE_MODE,tile.mode.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this,413 + tile.mode.ordinal,i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    override fun onStopListening() { listen?.cancel(); super.onStopListening() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
