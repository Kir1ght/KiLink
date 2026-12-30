package com.csqtt.client.direct

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal class RetryWindow {
    private var wait = 3000L
    val first get() = wait == 3000L
    fun reset() { wait = 3000L }
    @Synchronized fun failure(connectedMs: Long = 0): Long {
        if (connectedMs >= 90_000L) reset()
        val delay = wait
        wait = minOf(60_000L, wait * 2)
        return delay
    }
}

internal class HeartbeatGate {
    private var next = 0L
    @Synchronized fun allow(now: Long): Boolean {
        if (now < next) return false
        next = now + AutoPolicy.CHECK_MS
        return true
    }
}

internal enum class RecoveryLevel(val title: String, val period: Long, val silence: Long) {
    ECONOMY("Экономичная",30_000,90_000),
    NORMAL("Сбалансированная",20_000,45_000),
    FAST("Быстрая",15_000,25_000)
}

/** Require sustained outgoing activity. A quiet device or one lost packet cannot trigger a restart. */
internal class SilenceDetector {
    private var since = 0L
    private var sent = 0L
    private var samples = 0
    private var previous: IoPoint? = null
    fun observe(point: IoPoint, now: Long, threshold: Long): Boolean {
        val last = previous
        previous = point
        if (last == null || point.rx < 0 || last.tx < 0 || point.rx != last.rx || point.tx < last.tx) {
            since = now
            samples = 0
            sent = 0
        } else if (point.tx > last.tx) {
            if (samples++ == 0) since = now
            sent += point.tx - last.tx
            if (samples >= 3 && sent >= 1024 && now - since >= threshold) {
                previous = null
                return true
            }
        }
        return false
    }
}

internal object Recovery {
    val last = MutableStateFlow("")
    fun level(): RecoveryLevel? = if (!Options.on("recovery_enabled")) null else
        RecoveryLevel.entries.find { it.name == Direct.prefs.getString("recovery_level",null) } ?: RecoveryLevel.NORMAL

    private var vkRetryAt = 0L
    @Synchronized fun allowVk(now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (now < vkRetryAt) return false
        vkRetryAt = now + 180_000
        return true
    }

    fun record(ctx: Context, text: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.ROOT).format(java.util.Date())
        last.value = "$time · $text"
        deviceEvent("recovery_result","[VPN] $text")
        if (Options.on("recovery_notice")) Direct.scope.launch(Dispatchers.Main) {
            Toast.makeText(ctx,text,Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable internal fun RecoveryPanel() {
    var enabled by remember { mutableStateOf(Options.on("recovery_enabled")) }
    val last by Recovery.last.collectAsState()
    Text("Восстановление зависшего соединения",style = MaterialTheme.typography.titleMedium)
    Details("Дополнительная проверка при отправке без ответов. Xray повторно проверяет туннель, VK обновляет транспорт. Базовое восстановление при обрыве работает всегда.")
    Switch(enabled,{ enabled = it; Direct.prefs.edit().putBoolean("recovery_enabled",it).apply() })
    if (enabled) {
        var level by remember { mutableStateOf(Recovery.level()) }
        RecoveryLevel.entries.forEach { choice ->
            ChoiceRow(choice.title,level == choice) {
                level = choice
                Direct.prefs.edit().putString("recovery_level",choice.name).apply()
            }
        }
        Option("recovery_notice","Сообщать о восстановлении","Короткое сообщение после повторного подключения.")
    }
    if (last.isNotEmpty()) Details(last)
}
