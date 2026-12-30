package com.csqtt.client.ui.v2.screens.routing

import androidx.compose.ui.Alignment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.csqtt.client.direct.RuRouting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.csqtt.client.direct.TrafficProfile
import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.RuleMode
import com.csqtt.client.ui.v2.components.V2Card
import com.csqtt.client.ui.v2.design.V2Theme
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected

@Composable
internal fun TrafficEditor(profile: TrafficProfile, draft: TrafficProfile, edit: (TrafficProfile) -> Unit) {
    val strict by Direct.strict.collectAsState()
    V2Card(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Text("Правила трафика", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RuleMode.entries.forEach { mode ->
                FilterChip(draft.mode == mode, { edit(draft.copy(mode = mode)) }, { Text(mode.title) })
            }
        }
        when (draft.mode) {
            RuleMode.SIMPLE -> {
                Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (ru in listOf(false,true)) {
                        val chosen = draft.ru == ru
                        val colors = V2Theme.colors
                        V2Card(modifier = Modifier.weight(1f).semantics { selected = chosen },
                            color = if (chosen) colors.accentSoft else colors.surfaceElevated,
                            borderColor = if (chosen) colors.accent else null,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                            onClick = { edit(draft.copy(ru = ru)) }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (ru) "RU напрямую" else "Список доменов",
                                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                    color = if (chosen) colors.scheme.onPrimaryContainer else colors.textPrimary)
                                if (chosen) Icon(Icons.Filled.Check, null, Modifier.size(16.dp),
                                    tint = colors.scheme.onPrimaryContainer)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (draft.ru) {
                    Note("Вся зона .ru, .рф и .su и база RU — напрямую, кроме Force VPN (Google, YouTube, заблокированные сайты и др.). Остальное — через VPN.")
                } else {
                    Note("Список приложений определяет охват VPN. Для них можно добавить домены напрямую. Готовые списки RU отключены.")
                }
            }
            RuleMode.CLASSIC -> Note("Ручные правила ниже действуют в VK, Direct и Auto. Списки приложений, IP и доменов относятся к VK.")
        }
        if (profile != draft && !profile.review) Note("Не сохранено · сейчас: ${profile.title}.")
        if (strict) Note("Строгая защита Xray: в Direct и Auto блокировки действуют, прямой выход и исключения приложений отключены.")
        if (draft.review) Text("Прежний режим удалён. Его блокировки и исключения не перенесутся. Проверьте списки и нажмите «Применить». До этого запуск VPN приостановлен.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun AddressEditor(draft: TrafficProfile, locked: Boolean, edit: (TrafficProfile) -> Unit) {
    when {
        draft.enabled && draft.ru -> RuEditor(draft, locked, edit)
        draft.enabled -> V2Card {
            OutlinedTextField(draft.domains,{ edit(draft.copy(domains = it)) },Modifier.fillMaxWidth(),
                enabled = !locked,label = { Text("Домены напрямую") },placeholder = { Text("example.org") },maxLines = 5)
            if (locked) Note("Отключено в строгом режиме")
            Note("По одному домену в строке, включая поддомены. Оставьте пустым, чтобы выбирать только приложения.")
        }
        else -> V2Card {
            val manual = draft.manual
            Text("Ручные правила",style = MaterialTheme.typography.titleMedium)
            Note("Сначала эти правила сверху вниз, затем готовые списки. По одному домену, IP или CIDR в строке.")
            OutlinedTextField(manual.block,{ edit(draft.copy(manual = manual.copy(block = it))) },
                Modifier.fillMaxWidth(),label = { Text("Блокировать") },maxLines = 4)
            OutlinedTextField(manual.proxy,{ edit(draft.copy(manual = manual.copy(proxy = it))) },
                Modifier.fillMaxWidth(),label = { Text("Через VPN") },maxLines = 4)
            OutlinedTextField(manual.direct,{ edit(draft.copy(manual = manual.copy(direct = it))) },
                Modifier.fillMaxWidth(),enabled = !locked,label = { Text("Напрямую") },maxLines = 4)
            if (locked) Note("Отключено в строгом режиме")
            Note("При прямом подключении виден обычный IP. Правила действуют внутри VPN. Если имя скрыто, используйте IP.")
        }
    }
}

@Composable
private fun Toggle(title: String, value: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value,enabled = enabled,role = Role.Switch,onValueChange = change)
        .heightIn(min = 48.dp),verticalAlignment = Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style = MaterialTheme.typography.titleSmall)
        Switch(value,onCheckedChange = null,enabled = enabled)
    }
}

@Composable
private fun RuEditor(draft: TrafficProfile, locked: Boolean, update: (TrafficProfile) -> Unit) {
    val rules = draft.rules
    fun edit(value: RuRouting) = update(draft.copy(rules = value))
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val buffer = ByteArray(131073)
                    var size = 0
                    requireNotNull(resolver.openInputStream(uri)).use { input ->
                        while (size < buffer.size) {
                            val n = input.read(buffer,size,buffer.size-size)
                            if (n < 0) break
                            require(n > 0)
                            size += n
                        }
                    }
                    require(size < buffer.size)
                    RuRouting.importDocument(buffer.decodeToString(0,size,throwOnInvalidSequence = true))
                }
            }.onSuccess {
                edit(it)
                status = "Правила загружены. Проверьте и нажмите «Применить»."
            }.onFailure { status = (it as? IllegalArgumentException)?.message?.takeIf { msg -> "строка" in msg }
                ?: "Не удалось открыть правила KiLink RU. Списки не изменены." }
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            status = runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = rules.checked().portable().toString(2).toByteArray()
                    requireNotNull(resolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
                }
                "Правила сохранены в JSON."
            }.getOrElse { "Не удалось сохранить файл." }
        }
    }
    V2Card {
        Toggle("Российские IP",rules.ip,!locked) { edit(rules.copy(ip = it)) }
        Note("По регистрации сетей в РФ. Это не всегда фактическое расположение сервера.")
        Toggle("Локальная сеть напрямую",rules.lan,!locked) { edit(rules.copy(lan = it)) }
        Text("Исключения",style = MaterialTheme.typography.titleMedium)
        Note("По одному домену, IP или CIDR в строке. Сначала блокировка, затем VPN, затем прямые исключения. Ниже по приоритету — Force VPN и база RU.")
        OutlinedTextField(rules.block,{ edit(rules.copy(block = it)) },Modifier.fillMaxWidth(),
            label = { Text("Блокировать") },maxLines = 5)
        OutlinedTextField(rules.proxy,{ edit(rules.copy(proxy = it)) },Modifier.fillMaxWidth(),
            label = { Text("Всегда через VPN") },placeholder = { Text("bank.example.ru") },maxLines = 5)
        OutlinedTextField(rules.direct,{ edit(rules.copy(direct = it)) },Modifier.fillMaxWidth(),
            enabled = !locked,label = { Text("Ещё напрямую") },placeholder = { Text("example.com") },maxLines = 5)
        if (locked) Note("Отключено в строгом режиме")
        Note("При скрытом имени доменное правило может не сработать. В VK имя нужно до начала соединения, IPv6 недоступен.")
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton({ open.launch(arrayOf("application/json","text/plain","application/octet-stream")) }) { Text("Импорт JSON") }
            TextButton({
                runCatching { rules.checked() }.onSuccess { create.launch("KiLink-RU.json") }
                    .onFailure { status = it.message.orEmpty() }
            }) { Text("Экспорт JSON") }
        }
        if (status.isNotEmpty()) Note(status)
    }
}
@Composable
internal fun TrafficActions(draft: TrafficProfile, discard: () -> Unit, persist: suspend () -> Unit, saved: (TrafficProfile) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember(draft) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            TextButton(onClick = discard) { Text("Отменить") }
            Button(enabled = !saving,onClick = {
                saving = true
                scope.launch {
                    try {
                        val clean = draft.copy(review = false)
                        clean.writeTo(org.json.JSONObject())
                        check(com.csqtt.client.direct.SessionSwitch.pending.value == null) { "Дождитесь смены режима." }
                        persist()
                        clean.save(context)
                        com.csqtt.client.TunnelManager.reloadRules(context)
                        saved(clean)
                    } catch (e: Exception) {
                        error = e.message ?: "Не удалось применить правила."
                    } finally { saving = false }
                }
            }) { Text("Применить") }
        }
    }
}
@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
