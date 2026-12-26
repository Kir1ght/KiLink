package com.csqtt.client.direct

import android.app.Activity
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.root.AutoApn
import com.csqtt.client.root.RootAccess
import com.csqtt.client.ui.v2.components.V2Card
import kotlinx.coroutines.launch

@Composable
internal fun SettingsGroup(title: String, summary: String, icon: ImageVector, open: Boolean,
                          toggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    V2Card(contentPadding = PaddingValues(0.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = toggle).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                if (open) "Свернуть" else "Развернуть")
        }
        if (open) {
            HorizontalDivider()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), content = content)
        }
    }
}

@Composable
internal fun hasRadioJournal(): Boolean {
    val prefs = Direct.prefs
    fun pending() = prefs.contains("ownedSim") || RadioPolicy.pending()
    var value by remember(prefs) { mutableStateOf(pending()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = pending() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = pending()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}

@Composable
internal fun ChoiceRow(title: String, selected: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected,role = Role.RadioButton,onClick = click),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected,null)
        Spacer(Modifier.width(12.dp))
        Text(title,style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun StartupPanel() {
    Details("Сначала подключитесь вручную, чтобы разрешить VPN. Автозапуск использует текущий профиль VK или выбранный сервер. Активный VPN сохраняется.")
    StartupEvent.entries.forEach { event ->
        var rule by remember(event) { mutableStateOf(StartupRule.read(event)) }
        fun save(value: StartupRule) {
            rule = value
            value.save(event)
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().toggleable(rule.enabled, role = Role.Switch,
            onValueChange = { save(rule.copy(enabled = it)) }).heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(event.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Switch(rule.enabled, onCheckedChange = null)
        }
        if (rule.enabled) {
            Text("Режим", style = MaterialTheme.typography.labelLarge)
            Column(Modifier.selectableGroup()) {
                Mode.entries.forEach { mode ->
                    ChoiceRow(stringResource(mode.label), rule.mode == mode) { save(rule.copy(mode = mode)) }
                }
            }
            Text("Сеть", style = MaterialTheme.typography.labelLarge)
            Column(Modifier.selectableGroup()) {
                StartupNetwork.entries.forEach { network ->
                    ChoiceRow(network.title, rule.network == network) { save(rule.copy(network = network)) }
                }
            }
            if (rule.network == StartupNetwork.NAMED) {
                val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
                OutlinedTextField(rule.ssid, { save(rule.copy(ssid = it)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), isError = !validProfileName(rule.ssid),
                    label = { Text("Имя сети Wi-Fi (SSID)") })
                Details("Введите точное имя сети. Если Android скрывает имя, запуск пропускается. После перезагрузки имя может быть недоступно в фоне.")
                TextButton(onClick = { location.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
                    android.Manifest.permission.ACCESS_FINE_LOCATION)) }) { Text("Разрешить чтение имени Wi-Fi") }
            }
        }
    }
    Details("После перезагрузки проверка выполняется при первой разблокировке. «Только вручную» в профилях сетей запрещает автозапуск. После ручного отключения KiLink не подключится сам в той же сети до перезагрузки.")
}

@Composable
internal fun HomePanel() {
    val layout by Direct.home.collectAsState()
    Column {
        Toggle(R.string.home_compact,R.string.home_compact_hint,layout.compact) {
            Direct.layout(layout.copy(compact = it))
        }
        Toggle(R.string.home_first,R.string.home_first_hint,layout.firstOnLaunch) {
            Direct.layout(layout.copy(firstOnLaunch = it))
        }
        HorizontalDivider()
        layout.order.forEachIndexed { index,mode ->
            val title = stringResource(mode.label)
            val hidden = mode in layout.hidden
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text(title,Modifier.weight(1f),color = if (hidden) MaterialTheme.colorScheme.outline
                    else MaterialTheme.colorScheme.onSurface)
                IconButton(onClick = { Direct.layout(layout.move(mode,-1)) },enabled = index > 0) {
                    Icon(Icons.Rounded.KeyboardArrowUp,"Выше: $title")
                }
                IconButton(onClick = { Direct.layout(layout.move(mode,1)) },enabled = index < layout.order.lastIndex) {
                    Icon(Icons.Rounded.KeyboardArrowDown,"Ниже: $title")
                }
                IconButton(onClick = { Direct.layout(layout.toggle(mode)) },enabled = hidden || layout.visible.size > 1) {
                    if (hidden) Icon(Icons.Rounded.VisibilityOff,"Показать: $title")
                    else Icon(Icons.Rounded.Visibility,"Скрыть: $title")
                }
            }
        }
        Details("Стрелки меняют порядок, глаз скрывает вкладку. Автоматика продолжит работать.")
        if (layout != HomeLayout()) TextButton(onClick = { Direct.layout(HomeLayout()) }) {
            Text("Вернуть обычный вид")
        }
    }
}

@Composable
internal fun RootGatePanel() {
    val ctx = LocalContext.current.applicationContext
    val allowed by RootAccess.enabled.collectAsState()
    val journal by AutoApn.needsRestore.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val radio by Direct.dataWifi.collectAsState()
    val pending = hasRadioJournal()
    V2Card(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 5.dp)) {
        Toggle(R.string.root_gate,R.string.root_gate_hint,allowed) { confirm = true }
        if (message.isNotBlank()) Details(message)
        if (journal) Details(if (allowed) "Ожидает восстановления APN. Откройте «SIM и APN» в VK на мобильной сети."
            else "Ожидает восстановления APN. Потребуется root и работающий VK на мобильной сети.")
        if (pending && !radio) Details(if (allowed) "Проверьте отключённую сеть в разделе «Сеть и фон · root»."
            else "Проверьте Wi-Fi и мобильные данные в Android. KiLink ранее отключал сеть.")
    }
    if (confirm) Confirmation(if (allowed) "Отключить режим root?" else "Открыть функции root?",
        if (allowed) "KiLink выключит Авто APN и управление радиомодулями. Уже внесённые изменения SIM, Wi-Fi и исключения Doze останутся в Android. Если нужно, сначала восстановите их. Разрешение в KernelSU отзывается отдельно."
        else "Откроются настройки SIM, управление сетью и фоном. Каждая функция включается отдельно. При первом обращении к root проверьте запрос в KernelSU. Старые автоматические правила root не включатся.",
        if (allowed) R.string.kl_disable_root else R.string.kl_allow,{ confirm = false }) {
        confirm = false
        message = if (RootAccess.set(ctx,!allowed)) ""
            else "Сначала остановите подключение и дождитесь завершения операции."
    }
}

@Composable
internal fun WifiPanel(store: SettingsStore) {
    val ctx = LocalContext.current.applicationContext
    val auto by Direct.autoWifi.collectAsState()
    val policy by store.vkWifi.collectAsState(initial = VkWifi.KEEP)
    val gap by Direct.allowGap.collectAsState()
    val groups by Direct.catalog.groups.collectAsState()
    val selected by Direct.selected.collectAsState()
    val guard by Direct.strict.collectAsState()
    var switching by remember { mutableStateOf(false) }
    var destination by remember { mutableStateOf(Mode.AUTO) }
    var confirm by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf(-1L) }
    fun setPolicy(value: VkWifi) {
        Direct.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            store.saveVkWifi(value)
        }
    }
    fun idle(value: Mode?) {
        Direct.autoWifi.value = value
        Direct.prefs.edit().putBoolean("wifi",value != null).putBoolean("wifi_manual",value == Mode.MANUAL).apply()
        Direct.watch(ctx)
    }
    fun allow() {
        if (switching) {
            Direct.consent()
            setPolicy(if (destination == Mode.MANUAL) VkWifi.MANUAL else VkWifi.AUTO)
        } else idle(destination)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (request != SessionSwitch.generation) return@rememberLauncherForActivityResult
        if (it.resultCode == Activity.RESULT_OK && android.net.VpnService.prepare(ctx) == null) allow()
        else Direct.toast(R.string.dx_permission)
    }
    fun permission(replace: Boolean) {
        switching = replace
        request = SessionSwitch.generation
        val ask = android.net.VpnService.prepare(ctx)
        if (ask != null) launcher.launch(ask) else allow()
    }
    Column {
        Text("Если нет подключения",style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            ChoiceRow("Не запускать", auto == null) { idle(null) }
            for (mode in listOf(Mode.MANUAL, Mode.AUTO)) {
                ChoiceRow(if (mode == Mode.MANUAL) "Запускать Прямой" else "Запускать Авто", auto == mode) {
                    if (mode != auto) {
                        destination = mode
                        permission(false)
                    }
                }
            }
        }
        if (auto != null) Details(stringResource(R.string.dx_wifi_hint))
        HorizontalDivider()
        Text("Если работает VK",Modifier.padding(top = 12.dp),style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            VkWifi.entries.forEach { action ->
                ChoiceRow(action.title,policy == action) {
                    if (action != policy) {
                        if (action.target == null) setPolicy(action) else {
                            destination = action.target
                            confirm = true
                        }
                    }
                }
            }
        }
        Details(when (policy) {
            VkWifi.KEEP -> "Работающий туннель сохранится."
            VkWifi.PAUSE -> "VK отключится, трафик пойдёт напрямую. При потере Wi-Fi VK возобновится. Если имя выбранной сети скрыто, паузы не будет."
            VkWifi.MANUAL, VkWifi.AUTO -> if (guard) "Смена VK заблокирована защитой Xray."
                else "На мобильной сети KiLink попробует вернуть тот же профиль VK. Ручная команда отменяет возврат."
        })
        if (auto != null || policy.target != null) {
            if (auto == Mode.MANUAL || policy == VkWifi.MANUAL) {
                val node = groups.flatMap { it.nodes }.find { it.key == selected }
                Details(node?.let { "Прямой: ${it.title}" } ?: stringResource(R.string.manual_empty))
            }
            if (groups.isEmpty()) Details("Добавьте сервер в Прямом или Авто.")
            Details(stringResource(R.string.dx_monitor))
        }
        if (gap) TextButton(onClick = {
            SessionSwitch.cancelAuto(ctx)
            Direct.allowGap.value = false
            Direct.prefs.edit().putBoolean("gap_consent",false).apply()
            if (policy.target != null) setPolicy(VkWifi.KEEP)
        }) { Text("Отозвать согласие на смену VK ↔ Xray") }
    }
    if (confirm) Confirmation("Сменять VK на ${stringResource(destination.label)}?",
        "При переходе на рабочий Wi-Fi KiLink заменит мобильный VK без дополнительных вопросов. На мобильной сети попробует вернуть VK. При автоматической и ручной смене туннелей трафик может идти напрямую до подключения и при ошибке. Защита Xray запрещает такой переход.",
        R.string.kl_allow,{ confirm = false }) {
        confirm = false
        permission(true)
    }
}
