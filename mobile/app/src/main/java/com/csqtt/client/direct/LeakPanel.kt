package com.csqtt.client.direct

import android.content.Intent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable internal fun LeakPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by Direct.status.collectAsState()
    val vk by TunnelManager.vpnReady.collectAsState()
    val strict by Direct.strict.collectAsState()
    var report by remember(status.stage,vk,strict) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Text("Проверка защиты от утечек",style = MaterialTheme.typography.titleMedium)
    Details("Сверьте IP выхода Xray с результатом отдельного приложения KiLink Share. При проверке сервис ipify.org увидит адрес выхода. Раздача не включится.")
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                val store = SettingsStore(context)
                val white = store.isWhitelist.first()
                val apps = (if (white) store.whitelistApps else store.excludedApps).first()
                    .split(',').count { it.isNotBlank() }
                val rules = if (vk || (TrafficProfile.read(context).enabled && !strict))
                    (if (white) "Только выбранные: $apps" else "Исключения в настройках: $apps")
                else "Охват: все приложения, кроме KiLink"
                val exit = if (vk) "VK: независимый адрес выхода неизвестен."
                    else runCatching { checkExitIp(context,false) }.getOrNull() ?: "Выход Xray не подтверждён"
                report = "$rules\n$exit\nДля проверки IPv4, IPv6 и DNS откройте KiLink Share."
            } finally { busy = false }
        }
    },enabled = (status.stage == Stage.ONLINE || vk) && !busy) { Text("Проверить защиту") }
    if (report.isNotEmpty()) Text(report)
    TextButton({
        runCatching {
            context.startActivity(Intent().setClassName("com.kilink.next.share","com.kilink.next.share.LeakActivity"))
        }.onFailure { report = "Установите KiLink Share версии 2.4.9 или новее." }
    }) { Text("Проверить маршрут в KiLink Share") }
}
