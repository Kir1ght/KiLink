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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.csqtt.client.direct.TrafficProfile
import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.RuleMode
import com.csqtt.client.ui.v2.components.V2Card

@Composable
internal fun TrafficEditor(draft: TrafficProfile, edit: (TrafficProfile) -> Unit) {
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
                Toggle("RU напрямую", draft.ru) { edit(draft.copy(ru = it)) }
                if (draft.ru) {
                    Note(".ru, .рф, .su и российские сервисы в других зонах, включая vk.com и avito.st, идут напрямую. Остальное — через VPN. Выбирать приложения не нужно.")
                    Note("При прямом подключении виден ваш обычный IP.")
                } else {
                    Note("Один список для ВК, Direct и Auto. Белый — через VPN только выбранные приложения, чёрный — все, кроме выбранных.")
                }
            }
            RuleMode.CLASSIC -> Note("Приложения, адреса и домены только для ВК. В Direct и Auto весь трафик идёт через сервер.")
        }
        if (strict) Note("Строгая защита Xray: в Direct и Auto весь трафик через VPN. RU напрямую и списки приложений для них отключены.")
        if (draft.review) Text("Прежний режим удалён. Его блокировки и исключения не перенесутся. Проверьте списки и нажмите «Применить». До этого запуск VPN приостановлен.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    if (draft.ru && draft.enabled) RuEditor(draft.rules) { edit(draft.copy(rules = it)) }
}

@Composable
private fun Toggle(title: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value,role = Role.Switch,onValueChange = change)
        .heightIn(min = 48.dp),verticalAlignment = Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style = MaterialTheme.typography.titleSmall)
        Switch(value,onCheckedChange = null)
    }
}

@Composable
private fun RuEditor(rules: RuRouting, edit: (RuRouting) -> Unit) {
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
            }.onFailure { status = "Не удалось открыть правила KiLink RU. Списки не изменены." }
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
        Toggle("Российские IP",rules.ip) { edit(rules.copy(ip = it)) }
        Note("По регистрации сетей в РФ. Это не всегда фактическое расположение сервера.")
        Toggle("Локальная сеть напрямую",rules.lan) { edit(rules.copy(lan = it)) }
        Text("Исключения",style = MaterialTheme.typography.titleMedium)
        Note("По одному домену, IP или CIDR в строке. Поддомены включены. «Через VPN» имеет приоритет.")
        OutlinedTextField(rules.proxy,{ edit(rules.copy(proxy = it)) },Modifier.fillMaxWidth(),
            label = { Text("Всегда через VPN") },placeholder = { Text("bank.example.ru") },maxLines = 5)
        OutlinedTextField(rules.direct,{ edit(rules.copy(direct = it)) },Modifier.fillMaxWidth(),
            label = { Text("Ещё напрямую") },placeholder = { Text("example.com") },maxLines = 5)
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
internal fun TrafficActions(draft: TrafficProfile, discard: () -> Unit, saved: (TrafficProfile) -> Unit) {
    val context = LocalContext.current.applicationContext
    var error by remember(draft) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            TextButton(onClick = discard) { Text("Отменить") }
            Button(onClick = {
                try {
                    val clean = draft.copy(review = false)
                    clean.save(context)
                    saved(clean)
                } catch (e: IllegalStateException) { error = e.message.orEmpty() }
                catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
            }) { Text("Применить") }
        }
    }
}
@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
