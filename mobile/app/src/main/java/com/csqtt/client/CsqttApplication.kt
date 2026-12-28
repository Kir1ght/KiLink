package com.csqtt.client

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
class CsqttApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        com.csqtt.client.direct.Direct.initialize(this)
        com.csqtt.client.root.AutoApn.initialize(this)
        DeployManager.init(this)

        // The QS tile and the widgets follow the tunnel from process start, not from MainActivity:
        // a tile or widget tap starts the process too, and the tile is refreshed only on request.
        TunnelManager.initObservers(this)
        com.csqtt.client.direct.ModeWidgetProvider.observe(this)

        val settingsStore = SettingsStore(this)
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            settingsStore.appearance.collect { choice ->
                widgetAppearance = choice
                VpnWidgetProvider.updateAllWidgets(this@CsqttApplication)
                com.csqtt.client.direct.ModeWidgetProvider.repaint(this@CsqttApplication)
                runCatching {
                    contentResolver.notifyChange(android.net.Uri.parse(
                        "content://$packageName.sharestate/appearance"), null)
                }
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                settingsStore.loggingEnabled.collect { enabled ->
                    TunnelManager.isLoggingEnabled = enabled
                }
            } catch (e: Exception) {
                Log.e("CsqttApp", "Не удалось отслеживать флаг логирования: ${e.message}")
            }
        }
    }

    internal var widgetAppearance = com.csqtt.client.ui.v2.design.Appearance()
        private set
}
