package com.csqtt.client.direct

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                val rules = when {
                    vk && TunnelManager.serverRoutingActive.value -> "VK: действуют правила сервера."
                    !vk && strict -> "Строгая защита: прямые маршруты и исключения приложений отключены."
                    traffic.ruActive -> {
                        val names = withContext(Dispatchers.IO) { AppSelection.ruExclusions(context,traffic) }
                        "RU напрямую: исключено приложений: ${names.size}. Они используют реальный IP и системный DNS." +
                            if (names.isEmpty()) "" else "\n${names.joinToString()}"
                    }
                    else -> {
                        val coverage = if (!vk && !traffic.enabled) "Охват: все приложения, кроме KiLink"
                            else if (white) "Только выбранные: $apps" else "Исключения в настройках: $apps"
                        val bypass = if (traffic.enabled) traffic.domains else traffic.manual.direct
                        coverage + if (bypass.isBlank()) "" else "\nЕсть прямые маршруты: сайт может видеть ваш обычный IP."
                    }
                }
                val exit = if (vk) "VK: независимый адрес выхода неизвестен."
                    else runCatching { checkExitIp(context,false) }.getOrNull() ?: "Выход Xray не подтверждён"
                report = "$rules\n$exit"
            } finally { busy = false }
        }
    },enabled = (status.stage == Stage.ONLINE || vk) && !busy) { Text("Проверить подключение") }
    if (report.isNotEmpty()) Text(report)
}
