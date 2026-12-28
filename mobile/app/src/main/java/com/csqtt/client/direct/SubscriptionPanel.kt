package com.csqtt.client.direct

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private fun stamp(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(time))

private fun volume(bytes: Long): String {
    val units = listOf("Б","КиБ","МиБ","ГиБ","ТиБ","ПиБ","ЭиБ")
    var size = bytes.toDouble()
    var i = 0
    while (size >= 1024 && i < units.lastIndex) { size /= 1024; i++ }
    return if (i == 0) "$bytes Б" else "%.1f %s".format(size,units[i])
}

@Composable
private fun FeedSwitch(title: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style = MaterialTheme.typography.bodyMedium)
        Switch(checked,null,enabled = enabled)
    }
}

@Composable
internal fun SubscriptionPanel() {
    val catalog = Direct.catalog
    val groups by catalog.groups.collectAsState()
    val busy by catalog.busy.collectAsState()
    val message by catalog.message.collectAsState()
    val updates by Direct.autoUpdate.collectAsState()
    var adding by remember { mutableStateOf(false) }
    val feeds = groups.filter { it.url.isNotEmpty() }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Подписки: ${feeds.size}",Modifier.weight(1f),style = MaterialTheme.typography.titleSmall)
            TextButton(enabled = !busy,onClick = { adding = true }) { Text("Добавить") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Details(message)
        if (feeds.isEmpty()) Details("Добавьте HTTPS-ссылку. Локальные профили доступны в разделе «Direct».")
        else {
            FeedSwitch("Автообновление при запуске",updates,!busy) {
                Direct.autoUpdate.value = it
                Direct.prefs.edit().putBoolean("updates",it).apply()
                if (it) catalog.renewOld()
            }
            Details("Только для отмеченных активных подписок, если с обновления прошли сутки.")
            feeds.forEach { group -> key(group.id) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                SubscriptionRow(catalog,group,busy)
            } }
        }
    }
    if (adding) ImportDialog(catalog) { adding = false }
}

@Composable
internal fun SubscriptionRow(catalog: Catalog, group: Group, busy: Boolean) {
    val scope = rememberCoroutineScope()
    var review by remember(group) { mutableStateOf<CertificateReview?>(null) }
    var remove by remember(group) { mutableStateOf(false) }
    var restore by remember(group) { mutableStateOf(false) }
    val title = group.label.takeUnless { "://" in it || '?' in it || '/' in it } ?: "Подписка"
    Text(title,style = MaterialTheme.typography.titleSmall,maxLines = 1,overflow = TextOverflow.Ellipsis)
    Details("Серверов: ${group.storedCount} · Пропущено: ${group.skipped}")
    Details("Последнее обновление: ${stamp(group.lastSuccess)}")
    if (group.updated != group.lastSuccess) Details("Активная копия: ${stamp(group.updated)}")
    val usage = group.usage
    if (usage.used != null || usage.total != null) {
        Details("Трафик: ${usage.used?.let(::volume) ?: "—"} из ${usage.total?.let(::volume) ?: "—"}")
    }
    usage.expires?.let {
        Details((if (it <= System.currentTimeMillis()) "Срок истёк: " else "Действует до: ") + stamp(it))
    }
    FeedSwitch("Использовать серверы",group.enabled,!busy) { catalog.configure(group,enabled = it) }
    FeedSwitch("Обновлять автоматически",group.autoRefresh,!busy && group.enabled) {
        catalog.configure(group,autoRefresh = it)
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = !busy,onClick = { scope.launch { review = catalog.refresh(group).await()?.review } }) {
            Text("Обновить")
        }
        TextButton(enabled = !busy,onClick = { remove = true }) {
            Text("Удалить",color = MaterialTheme.colorScheme.error)
        }
    }
    group.previousAt?.let { time ->
        TextButton(enabled = !busy,onClick = { restore = true }) { Text("Вернуть копию от ${stamp(time)}") }
        if (restore) AlertDialog(onDismissRequest = { restore = false },
            title = { Text("Восстановить «$title»?") },
            text = { Text("Будет загружена копия от ${stamp(time)}. Текущая версия сохранится для возврата.") },
            confirmButton = { TextButton(onClick = { restore = false; catalog.rollback(group) }) { Text("Вернуть") } },
            dismissButton = { TextButton(onClick = { restore = false }) { Text("Отмена") } })
    }
    if (remove) Confirmation("Удалить «$title»?","Серверы и сохранённая копия будут удалены.",R.string.dx_remove,
        { remove = false }) { remove = false; catalog.remove(group) }
    review?.let { approval ->
        CertificateDialog(approval,{ review = null }) {
            review = null
            scope.launch { review = catalog.refresh(group,approval).await()?.review }
        }
    }
}
