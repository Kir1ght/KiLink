package com.csqtt.client.direct

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.csqtt.client.TunnelManager

@Composable
internal fun LinkOptionsPanel() {
    val status by Direct.status.collectAsState()
    val running by TunnelManager.running.collectAsState()
    val starting by TunnelManager.starting.collectAsState()
    val stopping by TunnelManager.stopping.collectAsState()
    val paused by TunnelManager.autoPausedForWifi.collectAsState()
    val pending by SessionSwitch.pending.collectAsState()
    val locked = status.active || running || starting || stopping || paused || pending != null
    var dns by remember { mutableStateOf(LinkOptions.savedDns) }
    var mtu by remember { mutableStateOf(LinkOptions.savedMtu) }
    val preset = LinkOptions.presets.entries.find { it.value == dns }?.key
    Column {
        Text("DNS: ${preset ?: dns.ifEmpty { "По умолчанию" }}")
        Text("MTU: " + when (mtu) {
            "" -> "1280 (по умолчанию)"
            LinkOptions.ADAPTIVE -> "По сети"
            else -> mtu
        })
        Text("Xray: DNS через DoH у выбранного провайдера из списка. Для прямых доменов — 77.88.8.8. Произвольные IP применяются в VK, для Xray используются Cloudflare и Google.",
            style = MaterialTheme.typography.bodySmall)
        if (locked) {
            Text("Для изменения настроек отключите туннель.", style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        var editing by remember { mutableStateOf(false) }
        if (!editing) {
            TextButton(onClick = { editing = true }) { Text("Изменить") }
            return@Column
        }
        var dnsChoice by remember { mutableStateOf(if (dns.isEmpty()) "" else preset ?: "custom") }
        var custom by remember { mutableStateOf(if (preset == null) dns else "") }
        var mtuChoice by remember { mutableStateOf(if (mtu.toIntOrNull() != null) "manual" else mtu) }
        var manual by remember { mutableStateOf(if (mtuChoice == "manual") mtu else "") }
        val invalidDns = dnsChoice == "custom" && LinkOptions.addresses(custom) == null
        val invalidMtu = mtuChoice == "manual" && LinkOptions.manual(manual) == null
        HorizontalDivider()
        Text("DNS", style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            ChoiceRow("По умолчанию", dnsChoice.isEmpty()) { dnsChoice = "" }
            LinkOptions.presets.forEach { (name, servers) ->
                ChoiceRow("$name · $servers", dnsChoice == name) { dnsChoice = name }
            }
            ChoiceRow("Свои серверы", dnsChoice == "custom") { dnsChoice = "custom" }
        }
        if (dnsChoice == "custom") {
            OutlinedTextField(custom, { custom = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Один или два IPv4 через запятую") }, isError = invalidDns,
                placeholder = { Text("1.1.1.1, 9.9.9.9") })
        }
        Text("MTU", style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            ChoiceRow("По умолчанию", mtuChoice.isEmpty()) { mtuChoice = "" }
            ChoiceRow("По сети при подключении", mtuChoice == LinkOptions.ADAPTIVE) {
                mtuChoice = LinkOptions.ADAPTIVE
            }
            ChoiceRow("Вручную", mtuChoice == "manual") { mtuChoice = "manual" }
        }
        if (mtuChoice == "manual") {
            OutlinedTextField(manual, { manual = it }, Modifier.fillMaxWidth(), singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                label = { Text("MTU: 1280–1360") }, isError = invalidMtu,
                supportingText = { Text("Не выше стандартного MTU режима.") })
        } else if (mtuChoice == LinkOptions.ADAPTIVE) {
            Text("Если MTU сети неизвестен, останется стандартное значение.",
                style = MaterialTheme.typography.bodySmall)
        }
        Button(enabled = !invalidDns && !invalidMtu, onClick = {
            val servers = if (dnsChoice == "custom") custom else LinkOptions.presets[dnsChoice].orEmpty()
            val size = if (mtuChoice == "manual") manual else mtuChoice
            if (LinkOptions.save(servers, size)) {
                dns = LinkOptions.savedDns
                mtu = LinkOptions.savedMtu
                editing = false
            }
        }) { Text("Сохранить") }
        TextButton(onClick = { editing = false }) { Text("Отмена") }
    }
}
