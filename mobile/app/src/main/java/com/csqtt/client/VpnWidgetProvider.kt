package com.csqtt.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.ui.v2.design.Appearance
import com.csqtt.client.ui.v2.design.themeColors

internal fun Context.widgetColors() = themeColors(
    (applicationContext as? CsqttApplication)?.widgetAppearance ?: Appearance(),
    resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES,
    progress = if (com.csqtt.client.ui.v2.components.confirmedSnapshot()) 1f else 0f
)

class VpnWidgetProvider : AppWidgetProvider() {

    companion object {
        fun updateAllWidgets(context: Context) {
            runCatching {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                val thisWidget = ComponentName(context, VpnWidgetProvider::class.java)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(thisWidget)
                if (appWidgetIds.isNotEmpty()) {
                    val intent = Intent(context, VpnWidgetProvider::class.java).apply {
                        action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, appWidgetIds)
                    }
                    context.sendBroadcast(intent)
                }
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val running = TunnelManager.running.value
        for (appWidgetId in appWidgetIds) {
            updateWidgetState(context, appWidgetManager, appWidgetId, running)
        }
    }

    private fun updateWidgetState(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        running: Boolean
    ) {
        val views = RemoteViews(context.packageName, R.layout.vpn_widget)
        val colors = context.widgetColors()
        views.setInt(R.id.widget_container, "setBackgroundColor", colors.surface.toArgb())
        views.setTextColor(R.id.widget_title, colors.textPrimary.toArgb())
        views.setInt(R.id.widget_toggle_btn, "setColorFilter",
            (if (running) colors.onAccent else colors.accent).toArgb())
        views.setInt(R.id.widget_toggle_btn, "setBackgroundColor",
            (if (running) colors.accent else colors.surfaceElevated).toArgb())

        if (running) {
            views.setTextViewText(R.id.widget_status, "Подключено")
            views.setTextColor(R.id.widget_status, colors.accent.toArgb())
        } else {
            views.setTextViewText(R.id.widget_status, "Отключено")
            views.setTextColor(R.id.widget_status, colors.textSecondary.toArgb())
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            appWidgetId,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        views.setOnClickPendingIntent(R.id.widget_container, openPendingIntent)

        val toggleIntent = Intent(context, VpnWidgetToggleReceiver::class.java).apply {
            action = VpnWidgetToggleReceiver.ACTION
        }
        val togglePendingIntent = PendingIntent.getBroadcast(
            context,
            appWidgetId + 1000,
            toggleIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        views.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePendingIntent)

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }
}
