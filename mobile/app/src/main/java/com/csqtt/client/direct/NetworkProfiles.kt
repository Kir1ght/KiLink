package com.csqtt.client.direct

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

internal enum class NetworkRule(val title: String) {
    DEFAULT("Общие настройки"), BLOCK("Только вручную"),
    AUTO("Xray · Auto"), MANUAL("Xray · Direct");

    fun idleTarget(fallback: Mode?): Mode? = when (this) {
        DEFAULT -> fallback
        BLOCK -> null
        AUTO -> Mode.AUTO
        MANUAL -> Mode.MANUAL
    }

    fun start(idle: Mode?, policy: VkWifi, mobileSession: Boolean, vkActive: Boolean,
              xrayActive: Boolean, stopped: Boolean, protected: Boolean): WifiStart =
        wifiStart(idle != null, policy, mobileSession, vkActive, xrayActive, stopped || this == BLOCK, protected)
}

internal fun validProfileName(name: String) = name.isNotBlank() && name.toByteArray().size <= 32 &&
    !name.equals("<unknown ssid>", true) && name.none { it < ' ' }

internal data class ProfileRules(
    val enabled: Boolean = false,
    val wifi: NetworkRule = NetworkRule.DEFAULT,
    val mobile: NetworkRule = NetworkRule.DEFAULT,
    val named: Map<String, NetworkRule> = emptyMap()
) {
    fun resolve(cellular: Boolean, ssid: String?): NetworkRule = when {
        !enabled -> NetworkRule.DEFAULT
        cellular -> mobile
        named.isEmpty() -> wifi
        ssid == null || !validProfileName(ssid) -> NetworkRule.BLOCK
        else -> named[ssid] ?: wifi
    }
}

@Suppress("DEPRECATION")
internal fun Context.profileSsid(): String? = runCatching {
    if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) !=
        PackageManager.PERMISSION_GRANTED) return null
    val manager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val raw = manager?.connectionInfo?.ssid ?: return null
    // Android can also report unquoted hex bytes. Never match those as a literal name.
    if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return null
    raw.removeSurrounding("\"").takeIf(::validProfileName)
}.getOrNull()

internal object NetworkProfiles {
    private const val ENABLED = "network_profiles_enabled"
    private const val WIFI = "network_profiles_wifi"
    private const val MOBILE = "network_profiles_mobile"
    private const val NAMED = "network_profiles_named"

    fun enabled() = Direct.prefs.getBoolean(ENABLED, false)

    fun read(): ProfileRules {
        val prefs = Direct.prefs
        fun rule(value: String?) = NetworkRule.entries.firstOrNull { it.name == value } ?: NetworkRule.BLOCK
        val named = prefs.getStringSet(NAMED, emptySet()).orEmpty().associate {
            it.substringAfter(':') to rule(it.substringBefore(':'))
        }
        return ProfileRules(enabled(), rule(prefs.getString(WIFI, NetworkRule.DEFAULT.name)),
            rule(prefs.getString(MOBILE, NetworkRule.DEFAULT.name)), named)
    }

    fun save(ctx: Context, rules: ProfileRules) {
        Direct.prefs.edit().putBoolean(ENABLED, rules.enabled)
            .putString(WIFI, rules.wifi.name).putString(MOBILE, rules.mobile.name)
            .putStringSet(NAMED, rules.named.map { (name, rule) -> "${rule.name}:$name" }.toSet()).apply()
        Direct.watch(ctx)
    }

    fun current(ctx: Context, cellular: Boolean): NetworkRule {
        if (!enabled()) return NetworkRule.DEFAULT
        val rules = read()
        return rules.resolve(cellular, if (!cellular && rules.named.isNotEmpty()) ctx.profileSsid() else null)
    }
}

@Composable
private fun RulePicker(title: String, rule: NetworkRule, change: (NetworkRule) -> Unit) {
    Text(title, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        NetworkRule.entries.forEach { option ->
            ChoiceRow(option.title, option == rule) { change(option) }
        }
    }
}

@Composable
internal fun NetworkProfilesPanel() {
    val ctx = LocalContext.current.applicationContext
    var saved by remember { mutableStateOf(NetworkProfiles.read()) }
    var draft by remember { mutableStateOf(saved) }
    var name by remember { mutableStateOf("") }
    var unavailable by remember { mutableStateOf(false) }
    fun fillCurrentName() {
        val ssid = ctx.profileSsid()
        unavailable = ssid == null
        if (ssid != null) name = ssid
    }
    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        fillCurrentName()
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().toggleable(draft.enabled, role = Role.Switch,
        onValueChange = { draft = draft.copy(enabled = it) }).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Профили сетей", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(draft.enabled, onCheckedChange = null)
    }
    if (draft.enabled) {
        Details("Xray запускается, только когда нет подключения. Для работающего VK действуют его настройки. «Только вручную» запрещает и автоматические переходы. Разрешение VPN выдайте при ручном запуске.")
        RulePicker("Wi-Fi по умолчанию", draft.wifi) { draft = draft.copy(wifi = it) }
        RulePicker("Мобильная сеть", draft.mobile) { draft = draft.copy(mobile = it) }
        Details("Общие настройки на мобильной сети не запускают Xray. На Wi-Fi они используют настройку «Если нет подключения».")
        draft.named.forEach { (ssid, rule) ->
            RulePicker("Wi-Fi «$ssid»", rule) { draft = draft.copy(named = draft.named + (ssid to it)) }
            TextButton(onClick = { draft = draft.copy(named = draft.named - ssid) }) { Text("Удалить сеть") }
        }
        OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Имя Wi-Fi (SSID)") })
        TextButton(onClick = {
            if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED) fillCurrentName()
            else location.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
                android.Manifest.permission.ACCESS_FINE_LOCATION))
        }) { Text("Подставить имя текущей сети") }
        if (unavailable) Details("Имя недоступно. Проверьте Wi-Fi, разрешение на точную геопозицию и службу геолокации Android.")
        TextButton(enabled = validProfileName(name) && name !in draft.named, onClick = {
            draft = draft.copy(named = draft.named + (name to NetworkRule.BLOCK))
            name = ""
        }) { Text("Добавить сеть") }
        Details("Укажите точное имя с учётом регистра. Имена хранятся на устройстве. Если есть именные правила, а Android скрывает имя сети, автозапуск на Wi-Fi отключён. Для чтения имени может понадобиться доступ к точной геопозиции.")
    }
    if (draft != saved) {
        Button(onClick = {
            NetworkProfiles.save(ctx, draft)
            saved = draft
        }) { Text("Сохранить профили") }
    }
}
