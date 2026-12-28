package com.csqtt.client.direct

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
    Text("Охват VPN и адрес выхода",style = MaterialTheme.typography.titleMedium)
    Details("Проверка покажет правила для приложений. В Direct и Auto сервис ipify.org увидит IPv4 выхода Xray. Проверка не охватывает DNS и IPv6.")
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                val store = SettingsStore(context)
                val white = store.isWhitelist.first()
                val apps = (if (white) store.whitelistApps else store.excludedApps).first()
                    .split(',').count { it.isNotBlank() }
                val traffic = TrafficProfile.read(context)
                val rules = if (traffic.ruActive && (vk || !strict))
                    "RU напрямую: для прямых соединений виден обычный IP. Список приложений не применяется."
                else if (vk || (traffic.enabled && !strict))
                    (if (white) "Только выбранные: $apps" else "Исключения в настройках: $apps")
                else "Охват: все приложения, кроме KiLink"
                val exit = if (vk) "VK: независимый адрес выхода неизвестен."
                    else runCatching { checkExitIp(context,false) }.getOrNull() ?: "Выход Xray не подтверждён"
                report = "$rules\n$exit"
            } finally { busy = false }
        }
    },enabled = (status.stage == Stage.ONLINE || vk) && !busy) { Text("Проверить подключение") }
    if (report.isNotEmpty()) Text(report)
}
