package com.csqtt.client.ui.v2.screens.routing

import androidx.compose.ui.Alignment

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
                Note("Один список для ВК, Прямого и Авто. Без правил по адресам и сайтам.")
                Note("Белый список — через туннель только выбранные приложения. Чёрный — все, кроме выбранных.")
            }
            RuleMode.CLASSIC -> Note("Приложения, адреса и домены только для ВК. В Прямом и Авто весь трафик идёт через сервер.")
        }
        if (strict) Note("Строгая защита Xray включена. В Прямом и Авто список приложений не применяется.")
        if (draft.review) Text("Прежний режим удалён. Его блокировки и исключения не перенесутся. Проверьте списки и нажмите «Применить». До этого запуск VPN приостановлен.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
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
