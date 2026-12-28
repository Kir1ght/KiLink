package com.csqtt.client.direct

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.widgetColors
import com.csqtt.client.MainActivity
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal fun Mode.widgetIntent(context: Context) = Intent(context, MainActivity::class.java)
    .setAction(Direct.OPEN_TILE)
    .putExtra(Direct.TILE_MODE, name)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

internal fun QuickTile.widgetCaption(backend: Mode, direct: Status, vkCaption: Int): Int {
    if (mode == Mode.VK) return vkCaption
    return when (status(backend, direct).stage) {
        Stage.OFF -> R.string.modes_widget_off
        Stage.ONLINE -> R.string.modes_widget_online
        Stage.WAIT -> R.string.modes_widget_wait
        Stage.BLOCKED -> R.string.modes_widget_retry
        Stage.FAILED -> R.string.modes_widget_error
        Stage.STARTING, Stage.SELECTING, Stage.VERIFY -> R.string.modes_widget_start
    }
}

class ModeWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids, captions())
        observe(context)
    }

    override fun onDisabled(context: Context) {
        observer?.cancel()
        observer = null
    }

    companion object {
        private var observer: Job? = null

        fun repaint(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            render(context, manager, manager.getAppWidgetIds(ComponentName(context, ModeWidgetProvider::class.java)), captions())
        }

        // Called on the main thread at process startup and when a widget is added.
        fun observe(context: Context) {
            if (observer?.isActive == true) return
            val app = context.applicationContext
            val provider = ComponentName(app, ModeWidgetProvider::class.java)
            val manager = AppWidgetManager.getInstance(app) ?: return
            if (manager.getAppWidgetIds(provider).isEmpty()) return
            observer = Direct.scope.launch(Dispatchers.Main) {
                combine(TunnelManager.running, TunnelManager.starting, TunnelManager.stopping,
                    TunnelManager.autoPausedForWifi, Direct.backend, Direct.status) { captions() }
                    .distinctUntilChanged().collect { labels ->
                        render(app, manager, manager.getAppWidgetIds(provider), labels)
                    }
            }
        }

        private fun captions(): Map<QuickTile, Int> {
            val vk = when {
                TunnelManager.stopping.value -> R.string.modes_widget_stop
                TunnelManager.autoPausedForWifi.value -> R.string.modes_widget_pause
                TunnelManager.starting.value -> R.string.modes_widget_start
                TunnelManager.running.value -> R.string.modes_widget_online
                else -> R.string.modes_widget_off
            }
            val backend = Direct.backend.value
            val status = Direct.status.value
            return QuickTile.entries.associateWith { it.widgetCaption(backend, status, vk) }
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray, labels: Map<QuickTile, Int>) {
            if (ids.isEmpty()) return
            val views = RemoteViews(context.packageName, R.layout.modes_widget)
            val colors = context.widgetColors()
            views.setInt(R.id.modes_container, "setBackgroundColor", colors.surface.toArgb())
            for ((tile, label) in labels) {
                val id = when (tile) {
                    QuickTile.VK -> R.id.modes_vk
                    QuickTile.MANUAL -> R.id.modes_manual
                    QuickTile.AUTO -> R.id.modes_auto
                }
                val title = context.getString(tile.title)
                val caption = context.getString(label)
                views.setTextViewText(id, context.getString(R.string.modes_widget_cell, title, caption))
                views.setContentDescription(id, context.getString(R.string.modes_widget_open, title, caption))
                val active = label == R.string.modes_widget_online
                views.setInt(id, "setBackgroundColor", (if (active) colors.accentSoft else colors.surfaceElevated).toArgb())
                views.setTextColor(id, (if (active) colors.accent else colors.textPrimary).toArgb())
                // Extras alone do not distinguish PendingIntents. All instances share one per mode.
                views.setOnClickPendingIntent(id, PendingIntent.getActivity(context, 7100 + tile.mode.ordinal,
                    tile.mode.widgetIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            manager.updateAppWidget(ids, views)
        }
    }
}
