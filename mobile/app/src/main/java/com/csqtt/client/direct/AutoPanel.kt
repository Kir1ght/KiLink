package com.csqtt.client.direct

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun AutoPanel(nodes: List<Node>) {
    val policy by Direct.autoPolicy.collectAsState()
    var editing by remember { mutableStateOf(false) }
    val count = nodes.count(policy::accepts)
    if (editing) {
        AutoEditor(nodes, policy) { editing = false }
        return
    }
    Surface(onClick = { editing = true }, shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Настроить автовыбор", style = MaterialTheme.typography.titleSmall)
                Details("От ${policy.slowMs} мс → до ${policy.targetMs} мс · два замера")
            }
            Text(if (policy.included == null) "Все · $count" else "$count из ${nodes.size}",
                color = MaterialTheme.colorScheme.primary)
        }
    }
    if (nodes.isNotEmpty() && count == 0) Details("Нет доступных серверов в выбранном списке.")
}

@Composable
private fun AutoEditor(nodes: List<Node>, saved: AutoPolicy, close: () -> Unit) {
    var slow by remember { mutableStateOf(saved.slowMs.toString()) }
    var target by remember { mutableStateOf(saved.targetMs.toString()) }
    var all by remember { mutableStateOf(saved.included == null) }
    var keys by remember { mutableStateOf(saved.included.orEmpty()) }
    var choosing by remember { mutableStateOf(false) }
    val status by Direct.status.collectAsState()
    val backend by Direct.backend.collectAsState()
    val count = nodes.count { it.key in keys }
    val valid = AutoPolicy.valid(slow.toIntOrNull() ?: 0, target.toIntOrNull() ?: 0)
    if (choosing) {
        ServerChecklist(nodes,keys) { result ->
            if (result != null) {
                keys = result
                all = false
            }
            choosing = false
        }
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Автовыбор", style = MaterialTheme.typography.titleMedium)
            Details("Проверка примерно каждые 15 с. Ищем замену только после двух медленных замеров TCP подряд.")
            Milliseconds("Искать замену от, мс",slow) { slow = it }
            Milliseconds("Новый сервер до, мс",target) { target = it }
            if (!valid) Text("Первый порог: 50–1500 мс. Второй должен быть меньше и выше нуля.",
                color = MaterialTheme.colorScheme.error)
            Details("Выигрыш от 30 мс и 25%. После смены — 2 минуты без оптимизации. При отказе туннеля ожидания нет. Для Hysteria 2 проверяется только работоспособность.")
            HorizontalDivider()
            ChoiceRow("Все серверы · ${nodes.size}",all) { all = true }
            ChoiceRow("Только выбранные · $count",!all) { choosing = true }
            if (!all) TextButton(onClick = { choosing = true }) { Text("Изменить список") }
            if (!all && status.node?.let { it.key !in keys } == true && backend == Mode.AUTO)
                Details("Текущий сервер исключён. После сохранения Авто переподключится.")
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("Отмена") }
                Button(enabled = valid && (all || count > 0), onClick = {
                    val policy = AutoPolicy(slow.toInt(),target.toInt(),if (all) null else keys)
                    policy.save(Direct.prefs)
                    Direct.autoPolicy.value = policy
                    close()
                }) { Text("Сохранить") }
            }
        }
    }
}

@Composable
private fun Milliseconds(title: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, { change(it.filter { c -> c in '0'..'9' }.take(4)) },
        label = { Text(title) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerChecklist(nodes: List<Node>, saved: Set<String>, done: (Set<String>?) -> Unit) {
    var keys by remember { mutableStateOf(saved) }
    var query by remember { mutableStateOf("") }
    val filtered = remember(query,nodes) {
        nodes.filter { it.title.contains(query.trim(),true) || it.host.contains(query.trim(),true) }
    }
    val count = nodes.count { it.key in keys }
    ModalBottomSheet(onDismissRequest = { done(null) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).imePadding().padding(horizontal = 18.dp)) {
            Text("Серверы Авто · $count",style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(query,{ query = it.take(100) },singleLine = true,
                modifier = Modifier.fillMaxWidth(),label = { Text("Имя или адрес") })
            Row {
                TextButton(onClick = { keys = keys + filtered.map { it.key } }) { Text("Все найденные") }
                TextButton(onClick = { keys = emptySet() }) { Text("Снять все") }
            }
            if (filtered.isEmpty()) Details("Нет подходящих серверов")
            LazyColumn(Modifier.weight(1f)) {
                items(filtered,key = { it.key }) { node ->
                    val included = node.key in keys
                    Row(Modifier.fillMaxWidth().clickable {
                        keys = if (included) keys - node.key else keys + node.key
                    }.padding(vertical = 8.dp),verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(included,null)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(node.title,maxLines = 2)
                            Details("${node.protocol} · ${node.host}:${node.port}")
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { done(null) }) { Text("Отмена") }
                Button(onClick = { done(keys) },enabled = count > 0) { Text("Готово") }
            }
        }
    }
}
