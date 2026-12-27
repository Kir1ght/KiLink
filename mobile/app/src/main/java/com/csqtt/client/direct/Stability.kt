package com.csqtt.client.direct

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal object Options {
    fun on(key: String) = Direct.prefs.getBoolean(key, false)
    fun saving(ctx: Context): Boolean {
        if (!on("adaptive_power")) return false
        val power = ctx.getSystemService(PowerManager::class.java)
        return power.isPowerSaveMode || !power.isInteractive
    }

    fun busy(ctx: Context, previous: IoPoint?, current: IoPoint?): Boolean {
        if (!on("protect_activity")) return false
        val mode = runCatching { ctx.getSystemService(AudioManager::class.java).mode }.getOrNull()
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
            largeTransfer(previous, current)
    }
}

internal fun largeTransfer(previous: IoPoint?, current: IoPoint?) =
    previous != null && current != null && previous.rx >= 0 && previous.tx >= 0 &&
        current.rx >= previous.rx && current.tx >= previous.tx &&
        (current.rx - previous.rx + (current.tx - previous.tx)) >= 2L * 1024 * 1024

/** Volatile history per physical network. No addresses, credentials or SSIDs on disk. */
internal class ServerHistory {
    private data class Entry(var mean: Int? = null, var penalty: Int = 0, var strikes: Int = 0,
                             var retry: Long = 0)
    private val entries = linkedMapOf<Pair<Long,String>,Entry>()
    private fun entry(network: Long, key: String) = entries.getOrPut(network to key) {
        if (entries.size >= 2048) entries.remove(entries.keys.first())
        Entry()
    }
    @Synchronized fun success(network: Long, key: String, ms: Int?) {
        val e = entry(network,key)
        if (ms != null) e.mean = e.mean?.let { (3 * it + ms) / 4 } ?: ms
        e.penalty /= 2
        e.strikes = 0
        e.retry = 0
    }
    @Synchronized fun failure(network: Long, key: String, now: Long, quarantine: Boolean) {
        val e = entry(network,key)
        e.penalty = (e.penalty + 250).coerceAtMost(2000)
        if (quarantine) {
            val minutes = when (++e.strikes) { 1 -> 5; 2 -> 30; else -> 120 }
            e.retry = now + minutes * 60_000L
        }
    }
    @Synchronized fun allowed(network: Long, key: String, now: Long) =
        (entries[network to key]?.retry ?: 0L) <= now
    @Synchronized fun cost(network: Long, key: String, ms: Int?): Int {
        val e = entries[network to key]
        val sample = ms ?: e?.mean ?: 1000
        return (sample * 2 + (e?.mean ?: sample)) / 3 + (e?.penalty ?: 0)
    }
    @Synchronized fun clear() = entries.clear()
}

internal val history = ServerHistory()

@Composable internal fun Option(key: String, title: String, hint: String, idleOnly: Boolean = false) {
    var checked by remember(key) { mutableStateOf(Options.on(key)) }
    val status by Direct.status.collectAsState()
    val pending by SessionSwitch.pending.collectAsState()
    val enabled = !idleOnly || (!status.active && pending == null)
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch) {
        checked = it
        Direct.prefs.edit().putBoolean(key,it).apply()
        if (!it && key in setOf("quarantine","rating")) history.clear()
    }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Details(if (enabled) hint else "Для изменения остановите Xray.")
        }
        Switch(checked, null, enabled = enabled)
    }
}

@Composable internal fun StabilityPanel() {
    Details("Авто · Прямой всегда остаётся на выбранном сервере.")
    Option("rating","Рейтинг серверов","Учитывать задержку и недавние сбои отдельно для каждой сети до закрытия процесса.")
    Option("quarantine","Карантин","Пропускать недоступные серверы на 5, 30 и 120 минут. Если недоступны все, Авто будет ждать.")
    TextButton(onClick = { history.clear() }) { Text("Сбросить рейтинг и карантин") }
    Option("protect_activity","Беречь звонки и загрузки","Отложить смену из-за пинга при звонке или большом трафике. При обрыве восстановление работает.")
    Option("reserve","Горячий резерв · эксперимент","Заранее проверять второй Xray. При обрыве пробовать его первым. Смена прерывает соединения, расход памяти и трафика выше.")
    Option("adaptive_power","Экономить заряд","В Прямом и Авто при погашенном экране или экономии Android проверять связь раз в минуту. Поиск ускорения и резерв приостанавливаются.")
}

@Composable internal fun UplinkPanel() {
    HorizontalDivider()
    Details("Эксперименты Xray · TCP без отдельного канала загрузки. Существующие соединения могут оборваться. Не совмещайте с управлением радио через root.")
    Option("handover","Переход Wi-Fi ↔ LTE","По возможности сохранить Xray, направляя новые подключения через текущую сеть.",true)
    Option("dual","Две сети","Чередовать новые TCP-подключения к серверу между Wi-Fi и мобильной сетью. Включает переходы. Расходует мобильный трафик даже на Wi-Fi.",true)
    HorizontalDivider()
    Option("share_enabled","Разрешить раздачу через KiLink Share","Для VK и Xray. Установите отдельное приложение KiLink Share и включите его в VPN. Проверка утечек работает и без этого разрешения.")
    Details("Включите защищённую точку доступа вручную. На клиенте укажите SOCKS5 с DNS через прокси. Только TCP к публичным IPv4. Правила прямого выхода продолжают действовать.")
}
