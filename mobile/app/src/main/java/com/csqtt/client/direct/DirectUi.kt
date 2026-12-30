@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.csqtt.client.direct

import com.csqtt.client.ui.v2.design.V2Shapes
import com.csqtt.client.ui.v2.components.ChoiceMenu
import com.csqtt.client.ui.v2.components.ChoiceList
import android.app.Activity
import android.app.StatusBarManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon as NativeIcon
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.v2.components.directConfirmed
import com.csqtt.client.ui.v2.components.KiriConnectionCard
import com.csqtt.client.TunnelManager
import com.csqtt.client.R
import com.csqtt.client.root.RootAccess
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

internal val Mode.label get() = when (this) {
    Mode.VK -> R.string.dx_vk
    Mode.MANUAL -> R.string.dx_direct
    Mode.AUTO -> R.string.dx_auto
}

@Composable
internal fun ModeBar() {
    val context = LocalContext.current
    val current by Direct.mode.collectAsState()
    val colors = MaterialTheme.colorScheme
    val status by Direct.status.collectAsState()
    val backend by Direct.backend.collectAsState()
    val running by TunnelManager.running.collectAsState()
    val starting by TunnelManager.starting.collectAsState()
    val stopping by TunnelManager.stopping.collectAsState()
    val paused by TunnelManager.autoPausedForWifi.collectAsState()
    val active = when {
        status.active -> backend
        running || starting || stopping || paused -> Mode.VK
        else -> null
    }
    val pending by SessionSwitch.pending.collectAsState()
    val message by SessionSwitch.notice.collectAsState()
    val blocking by SessionSwitch.blocking.collectAsState()
    if (blocking) {
        Details("Защита активна. До подключения интернет заблокирован.")
        Button(onClick = { SessionSwitch.cancelOrStop(context) }) { Text(label(R.string.dx_stop)) }
    }
    val gapTarget by SessionSwitch.askConsent.collectAsState()
    if (pending != null) {
        TextButton(onClick = { SessionSwitch.cancelOrStop(context) }) {
            Text("Запуск: ${label(pending!!.label)} · Отменить")
        }
    } else if (active != null && active != current) {
        TextButton(onClick = { Direct.changeMode(active) }) {
            Text("Сеанс: ${label(active.label)}" + when {
            active != Mode.VK -> " · ${label(status.caption)}"
            paused -> " · пауза"
            starting -> " · запуск"
            stopping -> " · остановка"
            else -> ""
            })
        }
    }
    if (message.isNotBlank()) Details(message)
    gapTarget?.let { target ->
        Confirmation("Разрешить смену VPN?", "Между VK и Xray KiLink временно блокирует трафик. При сбое блокировка останется до подключения или ручного отключения. Разрешить такие переходы в дальнейшем?",
            R.string.kl_allow,{ SessionSwitch.askConsent.value = null }) {
            Direct.consent()
            SessionSwitch.request(context,target)
        }
    }
    val layout by Direct.home.collectAsState()
    // A tile, an explicit server pick or a running connection can open a hidden mode.
    val modes = layout.order.filter { it !in layout.hidden || it == current || it == active }
    if (layout.compact && modes.size > 1) {
        var menu by remember { mutableStateOf(false) }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            val width = maxWidth
            Surface(onClick = { menu = !menu },color = colors.surfaceContainerHigh,shape = V2Shapes.Card,
                border = com.csqtt.client.ui.v2.design.V2Theme.surfaces.border) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Details("Режим")
                    Spacer(Modifier.weight(1f))
                    Text(label(current.label),color = colors.primary,fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(6.dp))
                    Icon(if (menu) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        "Выбрать режим", tint = colors.primary)
                }
            }
            ChoiceMenu(menu, { menu = false }, Modifier.width(width)) {
                ChoiceList(modes, current, { label(it.label) }, icon = {
                    when (it) {
                        Mode.VK -> Icons.Rounded.Call
                        Mode.AUTO -> Icons.Rounded.Speed
                        Mode.MANUAL -> Icons.Rounded.Language
                    }
                }, active = active) { mode ->
                    menu = false
                    Direct.changeMode(mode)
                }
            }
        }
        return
    }
    if (modes.size == 1) return
    Surface(color = colors.surfaceContainerHigh, shape = V2Shapes.Card,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.selectableGroup().padding(4.dp)) {
            for (mode in modes) {
                val on = current == mode
                val fill = if (on) colors.primary else colors.surfaceContainerHigh
                Surface(color = fill, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Box(Modifier.heightIn(min = 48.dp).selectable(on,role = Role.RadioButton) {
                        if (!on) Direct.changeMode(mode)
                    }.padding(horizontal = 4.dp),contentAlignment = Alignment.Center) {
                        Text((if (mode == active) "• " else "") + label(mode.label),color = if (on) colors.onPrimary else colors.onSurface,
                            fontWeight = FontWeight.SemiBold,style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Details(text: String, modifier: Modifier = Modifier) {
    Text(text,modifier,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Toggle(title: Int, info: Int, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value,role = Role.Switch,onValueChange = change)
        .padding(vertical = 10.dp),verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(label(title),style = MaterialTheme.typography.titleSmall,color = MaterialTheme.colorScheme.onSurface)
            Details(label(info))
        }
        Switch(value,onCheckedChange = null)
    }
}

@Composable
internal fun TileSettings() {
    val context = LocalContext.current
    QuickTile.entries.forEach { tile ->
        TextButton(onClick = { addTile(context,tile.mode) }) {
            Icon(Icons.Rounded.Add,null,Modifier.size(18.dp))
            Text(label(R.string.qs_add,label(tile.title)))
        }
    }
}

private fun addTile(context: Context, mode: Mode) {
    val tile = mode.quickTile
    val title = context.getString(tile.title)
    fun message(id: Int) = android.widget.Toast.makeText(context,context.getString(id,title),android.widget.Toast.LENGTH_LONG).show()
    if (Build.VERSION.SDK_INT >= 33) {
        runCatching {
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context,tile.service),title,
                NativeIcon.createWithResource(context,tile.icon),context.mainExecutor
            ) { result ->
                message(if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
                    R.string.qs_ready else R.string.qs_help)
            }
        }.onSuccess { return }
    }
    message(R.string.qs_help)
}

@Composable
internal fun DirectPanel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val groups by Direct.catalog.groups.collectAsState()
    val entries = remember(groups) { groups.flatMap { it.nodes }.distinctBy { it.key } }
    val loading by Direct.catalog.busy.collectAsState()
    val message by Direct.catalog.message.collectAsState()
    val mode by Direct.mode.collectAsState()
    val real by Direct.status.collectAsState()
    val backend by Direct.backend.collectAsState()
    val status = if (backend == mode) real else Status()
    val selection by Direct.selected.collectAsState()
    val updates by Direct.autoUpdate.collectAsState()
    val pending by SessionSwitch.pending.collectAsState()
    val requested = pending == mode
    val scores by Pings.scores.collectAsState()
    val progress by Pings.progress.collectAsState()
    val node = status.node ?: if (mode == Mode.MANUAL) entries.find { it.key == selection } else null
    val strict by Direct.strict.collectAsState()
    var add by remember { mutableStateOf(false) }
    var servers by remember { mutableStateOf(false) }
    var groupId by remember { mutableStateOf<String?>(null) }
    var permissionGeneration by remember { mutableStateOf(-1L) }
    var permissionMode by remember { mutableStateOf(mode) }
    var remove by remember { mutableStateOf<Group?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (permissionGeneration != SessionSwitch.generation || permissionMode != mode)
            return@rememberLauncherForActivityResult
        if (it.resultCode == Activity.RESULT_OK && android.net.VpnService.prepare(ctx) == null) {
            Direct.connect(ctx)
        } else Direct.toast(R.string.dx_permission)
    }
    fun start() {
        if (entries.isEmpty()) { add = true; return }
        if (mode == Mode.MANUAL && entries.none { it.key == selection }) { servers = true; return }
        val ask = android.net.VpnService.prepare(ctx)
        permissionGeneration = SessionSwitch.generation
        permissionMode = mode
        if (ask != null) launcher.launch(ask) else Direct.connect(ctx)
    }

    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 12.dp,bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val online = directConfirmed(status.stage,requested)
        KiriConnectionCard(
            route = if (mode == Mode.AUTO) "XRAY · AUTO" else "XRAY · DIRECT",
            state = if (requested) label(R.string.dx_start) else label(status.caption),
            detail = if (status.active && !online) "Отключить VPN — вернуть обычную сеть" else label(if (mode == Mode.AUTO) R.string.dx_auto_hint else R.string.dx_manual_hint),
            action = when {
                requested -> "Запуск…"
                status.active -> label(R.string.dx_stop)
                entries.isEmpty() -> "Добавить сервер"
                mode == Mode.MANUAL && node == null -> "Выбрать сервер"
                else -> label(R.string.dx_connect)
            },
            confirmed = online,
            pending = requested || (status.active && !online),
            enabled = !requested,
            onClick = { if (status.active) Direct.stop(ctx) else start() },
        )
        Surface(shape = V2Shapes.Card,color = colors.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),onClick = { if (entries.isEmpty()) add = true else { groupId = null; servers = true } }) {
            Row(Modifier.padding(16.dp),verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Language,null,tint = colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(node?.title ?: label(if (entries.isEmpty()) R.string.dx_empty else R.string.dx_servers),
                        maxLines = 2,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.titleMedium)
                    Details(node?.summary ?: label(R.string.dx_count,entries.size,groups.size))
                }
                (status.delay ?: scores[node?.address]?.ms.takeUnless { node?.udpOnly == true })?.let { Text(label(R.string.dx_ms,it),
                    color = colors.primary,style = MaterialTheme.typography.labelLarge) }
                Icon(Icons.Rounded.ChevronRight,label(R.string.dx_switch))
            }
        }
        progress?.let { Details(label(R.string.dx_progress,it.done,it.total)) }
        var expanded by remember(mode) { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
            Text(if (expanded) "Свернуть параметры" else "Параметры подключения")
        }
        if (expanded) {
        if (mode == Mode.AUTO) AutoPanel(entries)
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Text(label(R.string.dx_subs),Modifier.weight(1f),style = MaterialTheme.typography.titleMedium)
            FilledTonalButton(onClick = { add = true },enabled = !loading) {
                Icon(Icons.Rounded.Add,null,Modifier.size(18.dp))
                Text(label(R.string.dx_add))
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Details(message,Modifier.fillMaxWidth())
        for (group in groups) {
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { groupId = group.id; servers = true }.padding(vertical = 6.dp)) {
                    Text(group.label,maxLines = 1,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.titleSmall)
                    Details(label(R.string.dx_source,group.nodes.size,DateFormat.getDateTimeInstance(
                        DateFormat.SHORT,DateFormat.SHORT).format(Date(group.updated))))
                    if (group.pin != null) Details(label(R.string.dx_pinned))
                }
                if (group.url.isNotBlank()) IconButton(onClick = { Direct.catalog.refresh(group) },enabled = !loading) {
                    Icon(Icons.Rounded.Refresh,label(R.string.dx_reload))
                }
                IconButton(onClick = { remove = group },enabled = !loading) {
                    Icon(Icons.Rounded.DeleteOutline,label(R.string.dx_remove))
                }
            }
        }
        Surface(color = colors.surfaceContainer,shape = V2Shapes.Card) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Shield,null,tint = colors.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(label(R.string.dx_guard),style = MaterialTheme.typography.titleMedium)
                    }
                    Toggle(R.string.strict_xray,R.string.strict_hint,strict) {
                        if (!Direct.setStrict(it)) Direct.toast(R.string.strict_busy)
                    }
                    Details(label(when {
                        status.active -> R.string.dx_guard_active
                        else -> R.string.dx_guard_off
                    }),Modifier.padding(top = 6.dp))
                HorizontalDivider()
                Toggle(R.string.dx_update_title,R.string.dx_update_hint,updates) {
                    Direct.autoUpdate.value = it
                    Direct.prefs.edit().putBoolean("updates",it).apply()
                    if (it) Direct.catalog.renewOld()
                }
                Details("Автоподключение: Настройки → Wi-Fi")
            }
        }
        OutlinedButton(onClick = { addTile(ctx,mode) },modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Add,null,Modifier.size(18.dp))
            Text(label(R.string.qs_add,label(mode.quickTile.title)))
        }
        }
    }

    if (add) ImportDialog { add = false }
    if (servers) ServerSheet(entries,groups,groupId) { servers = false }
    remove?.let { group ->
        Confirmation(label(R.string.dx_remove),label(R.string.dx_remove_group,group.label),R.string.dx_remove,
            { remove = null }) { Direct.catalog.remove(group); remove = null }
    }
}

@Composable
internal fun DeviceControlsPanel() {
    val allowed by RootAccess.enabled.collectAsState()
    if (!allowed) return
    val ctx = LocalContext.current.applicationContext
    val enabled by Direct.exclusive.collectAsState()
    val oldPolicy by Direct.dataWifi.collectAsState()
    val status by Direct.dataStatus.collectAsState()
    var confirm by remember { mutableStateOf("") }
    val busy by DeviceChanges.busy.collectAsState()
    val notice by DeviceChanges.notice.collectAsState()
    val refreshed by DeviceChanges.revision.collectAsState()
    var exempt by remember(refreshed) { mutableStateOf(BackgroundPolicy.exempt(ctx)) }
    val owned = Direct.prefs.getBoolean(BackgroundPolicy.OWNED,false)
    // The owner may also change battery settings outside Kiritunnel.
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) exempt = BackgroundPolicy.exempt(ctx)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    Column(Modifier.fillMaxWidth()) {
        Text("Wi-Fi и мобильные данные",style = MaterialTheme.typography.titleMedium)
        ChoiceRow("Управляет Android",!oldPolicy) {
            if (!busy && oldPolicy) { Direct.setRadios(false); Direct.watch(ctx) }
        }
        ChoiceRow("Отключать данные на Wi-Fi",oldPolicy && !enabled) {
            if (!busy && (!oldPolicy || enabled)) confirm = "data"
        }
        ChoiceRow(label(R.string.dx_data_title),enabled) {
            if (!busy && !enabled) confirm = "radios"
        }
        Details(when {
            enabled -> "При мобильном интернете Wi-Fi выключен и не ищет сети. Для автоматического перехода на Wi-Fi выберите другой вариант."
            oldPolicy -> "Wi-Fi продолжает искать сети. При потере проверенного Wi-Fi вернутся только данные, отключённые KiLink."
            else -> "Автоподключение VPN работает без отключения радиомодулей."
        })
        val pending = hasRadioJournal()
        if (!oldPolicy && pending) {
            TextButton(onClick = { Direct.setRadios(false); Direct.watch(ctx) }) {
                Text("Восстановить сеть, отключённую KiLink")
            }
        }
        if (status != 0) Details(label(status))
        if (owned && !exempt) Details("Android не подтверждает исключение Doze. Отключите настройку перед повторной попыткой.")
        if (exempt && !owned) {
            Details("Фон: Android уже разрешает работу без ограничений Doze. Это системное исключение не меняется.")
        } else {
            Toggle(R.string.kl_power,R.string.kl_power_hint,owned) { value ->
                if (!busy) { if (value) confirm = "power" else DeviceChanges.request(ctx,"remove") }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (notice.isNotBlank()) Details(notice)
    }
    if (confirm.isNotBlank()) {
        val op = confirm
        Confirmation(label(if (op == "power") R.string.kl_power else R.string.dx_data_prompt),
            when (op) {
                "data" -> "KiLink через root отключит мобильные данные на проверенном Wi-Fi. При потере Wi-Fi вернёт их для той же SIM. Связь может прерваться. После принудительной остановки может понадобиться включить данные вручную."
                "radios" -> label(R.string.dx_data_body)
                else -> label(R.string.kl_power_consent)
            },
            R.string.auto_apn_enable, { confirm = "" }) {
                confirm = ""
                DeviceChanges.request(ctx,op)
            }
    }
}

@Composable
internal fun Confirmation(title: String, body: String, ok: Int, cancel: () -> Unit, action: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(title) },text = {
        Text(body,Modifier.verticalScroll(rememberScrollState()))
    },confirmButton = { TextButton(onClick = action) { Text(label(ok)) } },
        dismissButton = { TextButton(onClick = cancel) { Text(label(R.string.root_cancel)) } })
}

@Composable
internal fun CertificateDialog(review: CertificateReview, cancel: () -> Unit, accept: () -> Unit) {
    var checked by remember(review) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(label(if (review.changed) R.string.dx_tls_new else R.string.dx_tls_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(review.origin,style = MaterialTheme.typography.titleMedium)
                Details(label(R.string.dx_tls_why))
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest,shape = V2Shapes.Field) {
                    SelectionContainer {
                        Text(review.digest.chunked(16).joinToString("\n"),Modifier.fillMaxWidth().padding(12.dp),
                            fontFamily = FontFamily.Monospace,style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Details(label(R.string.dx_tls_scope))
                Row(Modifier.fillMaxWidth().toggleable(checked,role = Role.Checkbox) { checked = it }
                    .padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked,null)
                    Text(label(R.string.dx_tls_ok),Modifier.padding(start = 12.dp))
                }
            }
        },
        confirmButton = { Button(enabled = checked,onClick = accept) { Text(label(R.string.dx_tls_apply)) } },
        dismissButton = { TextButton(onClick = cancel) { Text(label(R.string.root_cancel)) } }
    )
}

@Composable
internal fun ImportDialog(catalog: Catalog = Direct.catalog, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val emptyClipboard = label(R.string.dx_clip_empty)
    var text by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var waiting by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<CertificateReview?>(null) }

    fun submit(task: () -> Deferred<ImportIssue?>) {
        if (waiting) return
        keyboard?.hide()
        problem = ""
        waiting = true
        scope.launch {
            val result = try { task().await() } finally { waiting = false }
            if (result == null) close() else {
                problem = result.message
                review = result.review
            }
        }
    }

    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) submit { catalog.addFile(uri,title) }
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label(R.string.dx_input),style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(value = title,onValueChange = { title = it.take(100) },enabled = !waiting,
                modifier = Modifier.fillMaxWidth(), placeholder = { Text(label(R.string.dx_name)) },singleLine = true)
            if (text.length <= 4096) {
                OutlinedTextField(value = text,onValueChange = { text = it; problem = "" },minLines = 2,maxLines = 3,
                    enabled = !waiting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text(label(R.string.dx_uri)) })
            } else Details(label(R.string.dx_large,text.length))
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = {
                    val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                    val item = clip?.takeIf { it.itemCount != 0 }?.getItemAt(0)
                    val value = (item?.text?.toString() ?: item?.uri?.toString()).orEmpty().trimFeed()
                    if (value.isBlank()) problem = emptyClipboard
                    else { text = value; problem = "" }
                },enabled = !waiting,modifier = Modifier.weight(1f)) { Text(label(R.string.dx_paste)) }
                FilledTonalButton(onClick = { file.launch(arrayOf("*/*")) },enabled = !waiting,
                    modifier = Modifier.weight(1f)) { Text(label(R.string.dx_files)) }
            }
            if (waiting) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Details(label(R.string.dx_reading))
            } else if (problem.isNotEmpty()) {
                Text(problem,style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.error)
            } else Details(label(R.string.dx_privacy))
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp),horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text(label(if (waiting) R.string.dx_done else R.string.root_cancel)) }
                Button(onClick = { submit { catalog.add(text,title) } }, enabled = !waiting && text.isNotBlank()) {
                    Text(label(if (problem.isEmpty()) R.string.dx_add else R.string.dx_retry))
                }
            }
        }
    }
    review?.let { current ->
        CertificateDialog(current, { review = null }) {
            review = null
            submit { catalog.add(text,title,current) }
        }
    }
}

@Composable
private fun ServerSheet(nodes: List<Node>, groups: List<Group>, groupId: String?, close: () -> Unit) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }
    var filterId by remember { mutableStateOf(groupId) }
    val source = groups.find { it.id == filterId }
    val state by Direct.status.collectAsState()
    val selected by Direct.selected.collectAsState()
    val scores by Pings.scores.collectAsState()
    val progress by Pings.progress.collectAsState()
    val all = source?.nodes ?: nodes
    var order by remember { mutableStateOf(ServerOrder.entries.find { it.name == Direct.prefs.getString("server_order",null) } ?: ServerOrder.FASTEST) }
    val filtered = remember(query,all,scores,order) {
        val term = query.trim()
        order.sort(all.filter { term.isEmpty() || it.title.contains(term,true) || it.host.contains(term,true) ||
            it.summary.contains(term,true) }, scores)
    }
    ModalBottomSheet(onDismissRequest = close,sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.91f).imePadding().padding(horizontal = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label(R.string.dx_servers),Modifier.weight(1f),style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = {
                    val net = ctx.physical()
                    if (net != null) Pings.measure(net,all) else Direct.toast(R.string.dx_fetch_error)
                },enabled = progress == null && all.isNotEmpty()) { Text(label(R.string.dx_measure)) }
                IconButton(onClick = close) { Icon(Icons.Rounded.Close,label(R.string.dx_done)) }
            }
            Details(label(R.string.dx_switch_hint))
            OutlinedTextField(query,{ query = it.take(120) },singleLine = true,modifier = Modifier.fillMaxWidth(),
                label = { Text(label(R.string.dx_search)) },leadingIcon = { Icon(Icons.Rounded.Search,null) })
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in ServerOrder.entries) FilterChip(order == choice,{
                    order = choice
                    Direct.prefs.edit().putString("server_order",choice.name).apply()
                },{ Text(choice.title) })
            }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(source == null,{ filterId = null },{ Text(label(R.string.dx_all)) })
                for (g in groups) FilterChip(source == g,{ filterId = g.id },{ Text(g.label.take(35)) })
            }
            progress?.let { Details(label(R.string.dx_progress,it.done,it.total)) }
            if (filtered.isEmpty()) Details(label(R.string.dx_list_empty))
            LazyColumn(Modifier.weight(1f)) {
                items(filtered,key = { it.key }) { n ->
                    val marked = n.key == selected
                    Row(Modifier.fillMaxWidth().clickable {
                        Direct.select(n)
                        if (Direct.active && Direct.backend.value == Mode.MANUAL && Direct.mode.value == Mode.MANUAL) Direct.connect(ctx,false)
                        else Direct.changeMode(Mode.MANUAL)
                        close()
                    }.padding(vertical = 12.dp),verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(marked,null)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(n.title,maxLines = 1,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.titleSmall)
                            Details(n.summary + " · " + n.host + ":" + n.port)
                        }
                        if (!n.udpOnly) scores[n.address]?.let { Text(label(R.string.dx_ms,it.ms),color = MaterialTheme.colorScheme.primary) }
                    }
                }
            }
        }
    }
}
