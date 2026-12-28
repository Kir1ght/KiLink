package com.csqtt.client.direct

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import com.csqtt.client.root.RootAccess

internal data class SecuritySnapshot(
    val phases: TunnelPhases, val vkTraffic: Boolean, val rootAllowed: Boolean,
    val strict: Boolean, val gap: Boolean
) {
    fun report() = buildString {
        fun flag(value: Boolean) = if (value) "да" else "нет"
        appendLine("KiLink · локальная диагностика")
        appendLine(phases.describe())
        if (phases.vk == VkPhase.RUNNING) {
            appendLine("VK · трафик подтверждён: ${flag(vkTraffic)}")
            if (!vkTraffic) appendLine("Если связь не появилась, проверьте сеть и перезапустите VK.")
        }
        if (phases.direct == Stage.FAILED || phases.direct == Stage.BLOCKED)
            appendLine("Проверьте подключение к сети и попробуйте другой сервер.")
        appendLine("Функции root: ${flag(rootAllowed)}")
        appendLine("Direct/Auto · строгая защита: ${flag(strict)}")
        appendLine("Переход между VK и Xray с разрывом разрешён: ${flag(gap && !strict)}")
        if (!strict && gap) appendLine("Разрешение можно отозвать в разделе Wi-Fi.")
        append("При обрыве Xray служба удерживает VPN для подключённых приложений. «Отключить VPN» возвращает обычную сеть.")
    }
}

private fun diagnose() = SecuritySnapshot(
    phases = currentPhases(), vkTraffic = TunnelManager.trafficConfirmed.value,
    rootAllowed = RootAccess.allowed, strict = Direct.strict.value, gap = Direct.allowGap.value
).report()

private fun shareDiagnostic(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    runCatching { context.startActivity(Intent.createChooser(send, "Поделиться отчётом")) }
        .onFailure { Toast.makeText(context, "Не удалось открыть меню отправки", Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun SecurityPanel() {
    val context = LocalContext.current
    var report by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val state by IncidentRecorder.state.collectAsState()
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Центр безопасности", style = MaterialTheme.typography.titleMedium)
            Details("Разовая проверка настроек и состояния туннелей без сетевых запросов.")
            report?.let { Details(it) }
            Row {
                TextButton(onClick = { report = diagnose() }) {
                    Text(if (report == null) "Проверить" else "Обновить")
                }
                report?.let { text ->
                    TextButton(onClick = { shareDiagnostic(context, text) }) { Text("Поделиться") }
                    TextButton(onClick = { report = null }) { Text("Скрыть") }
                }
            }
            HorizontalDivider()
            Text("Чёрный ящик", style = MaterialTheme.typography.titleSmall)
            val session = state
            if (session == null) {
                Details("Выключен. Чтобы разобраться в обрыве, начните запись перед повтором проблемы.")
                OutlinedButton(onClick = { confirm = true }) { Text("Записать на 10 минут") }
            } else {
                val status = if (session.recording) "Идёт запись" else "Остановлено"
                Details("$status · событий: ${session.count} · до удаления: ${session.secondsLeft} с")
                Row {
                    if (session.recording) TextButton(onClick = IncidentRecorder::stop) { Text("Стоп") }
                    TextButton(onClick = {
                        IncidentRecorder.report()?.let { shareDiagnostic(context, it) }
                    }) { Text("Поделиться") }
                    TextButton(onClick = IncidentRecorder::delete) { Text("Удалить") }
                }
            }
        }
    }
    if (confirm) Confirmation("Разрешить запись на 10 минут?",
        "Только в памяти: последние 40 состояний туннелей и секунды от старта, в том числе в фоне. Без журналов, адресов, ключей и идентификаторов. Удаление через 10 минут от старта, даже после остановки. Отправка только по вашему выбору. Переданные копии останутся у получателей.",
        R.string.kl_allow, { confirm = false }) {
        confirm = false
        IncidentRecorder.consent()
    }
}
