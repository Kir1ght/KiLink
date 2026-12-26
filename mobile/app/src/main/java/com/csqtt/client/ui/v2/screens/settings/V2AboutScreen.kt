package com.csqtt.client.ui.v2.screens.settings

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.v2.components.V2TopBar

@Composable
fun V2AboutScreen(version: String, onBack: () -> Unit, onCheckUpdates: () -> Unit = {}, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val assets = context.assets
    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { Toast.makeText(context,url,Toast.LENGTH_LONG).show() }
    }
    val files = remember { assets.list("licenses").orEmpty().sorted() }
    var selected by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        V2TopBar(title = "О приложении", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("KiLink", style = MaterialTheme.typography.headlineMedium)
            Text(version, color = MaterialTheme.colorScheme.primary)
            Text("Android-клиент для VK-туннеля и прямого VPN. Независимая модификация FOCSQ и CSQTT. " +
                "Оригинальные компоненты принадлежат их авторам.")
            HorizontalDivider()
            Text("Лицензии и авторы", style = MaterialTheme.typography.titleMedium)
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Kir1ght", style = MaterialTheme.typography.titleLarge)
                    Text("Главный автор KiLink", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { open("https://github.com/Kir1ght/KiLink") }, modifier = Modifier.fillMaxWidth()) {
                        Text("Репозиторий Kir1ght/KiLink")
                    }
                    TextButton(onClick = { open("https://github.com/Kir1ght") }, modifier = Modifier.fillMaxWidth()) {
                        Text("Профиль @Kir1ght на GitHub")
                    }
                }
            }
            files.forEach { name ->
                OutlinedButton(onClick = { selected = name }, modifier = Modifier.fillMaxWidth()) { Text(name) }
            }
        }
    }
    selected?.let { name ->
        val body = remember(name) { runCatching { assets.open("licenses/$name").bufferedReader().use { it.readText() } }
            .getOrElse { "Не удалось открыть документ" } }
        AlertDialog(onDismissRequest = { selected = null }, title = { Text(name) }, text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(body, style = MaterialTheme.typography.bodySmall) }
            }
        }, confirmButton = { TextButton(onClick = { selected = null }) { Text("Закрыть") } })
    }
}
