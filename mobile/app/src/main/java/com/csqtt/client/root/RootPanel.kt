package com.csqtt.client.root

import com.csqtt.client.ui.v2.design.V2Shapes
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class Edit(val current: ApnState, val target: Int?)
private val labels = listOf(R.string.root_apn_none, R.string.root_apn_pap, R.string.root_apn_chap, R.string.root_apn_both)
private fun authLabel(id: Int) = labels.getOrNull(id) ?: R.string.root_apn_default
private fun simLabel(context: Context, sim: DataSim) =
    sim.slot?.let { context.getString(R.string.root_apn_slot, it + 1) }
        ?: context.getString(R.string.root_apn_sub, sim.id)

private fun issueLabel(reason: ApnIssue) = when (reason) {
    ApnIssue.ROOT -> R.string.root_apn_denied
    ApnIssue.TIMEOUT -> R.string.root_apn_timeout
    ApnIssue.NO_SIM -> R.string.root_apn_no_sim
    ApnIssue.NO_APN -> R.string.root_apn_missing
    ApnIssue.AMBIGUOUS -> R.string.root_apn_many
    ApnIssue.UNSUPPORTED -> R.string.root_apn_invalid
    ApnIssue.READ_ONLY -> R.string.root_apn_locked
    ApnIssue.CHANGED -> R.string.root_apn_changed
    ApnIssue.STORAGE -> R.string.root_apn_storage
    ApnIssue.VERIFY -> R.string.root_apn_failed
    ApnIssue.PROVIDER -> R.string.root_apn_provider
}

private fun openApn(context: Context) {
    for (action in listOf(Settings.ACTION_APN_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)) {
        if (runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
    Toast.makeText(context, R.string.root_apn_no_settings, Toast.LENGTH_LONG).show()
}

@Composable
private fun RowScope.Choice(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    weight: Float = 1f,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (selected) colors.primary else colors.surfaceContainerHigh)
    val ink by animateColorAsState(if (selected) colors.onPrimary else colors.onSurface)
    Surface(
        modifier = Modifier.weight(weight).alpha(if (enabled || selected) 1f else com.csqtt.client.ui.v2.design.Emphasis.Disabled),
        color = fill,
        contentColor = ink,
        shape = V2Shapes.Row,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = 3.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun RootPanel(modifier: Modifier = Modifier) {
    val allowed by RootAccess.enabled.collectAsState()
    if (!allowed) return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Edit?>(null) }
    var consent by remember { mutableStateOf<ApnState?>(null) }
    val automatic by AutoApn.selected.collectAsState()
    val automaticStatus by AutoApn.status.collectAsState()
    val changing by AutoApn.busy.collectAsState()
    val needsRestore by AutoApn.needsRestore.collectAsState()
    val latest by AutoApn.latest.collectAsState()
    val waiting by TunnelManager.waitingForNetwork.collectAsState()
    var state by remember { mutableStateOf(latest) }
    var backedUp by remember { mutableStateOf(AndroidApn.hasBackup(context)) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    val colors = MaterialTheme.colorScheme
    val fontScale = LocalDensity.current.fontScale

    fun toast(label: Int) = Toast.makeText(context, label, Toast.LENGTH_LONG).show()

    LaunchedEffect(latest, changing) {
        latest?.let { state = it }
        backedUp = AndroidApn.hasBackup(context)
        if (changing) pending = null
    }

    fun runApn(edit: Edit? = null, select: Int? = null, enableAuto: Boolean = false) {
        if (busy || changing) return
        if ((edit != null || select != null) && !AndroidApn.writable(context)) {
            message = R.string.auto_apn_mobile_only
            return
        }
        busy = true
        message = 0
        scope.launch {
            try {
                val current = if (edit != null) AutoApn.manualEdit(context, edit.current, edit.target)
                    else AndroidApn.inspect(context)
                state = current
                if (enableAuto) {
                    if (alternateAuth(current.row.auth) == null) message = R.string.auto_apn_choose
                    else consent = current
                } else if (edit != null) toast(R.string.root_apn_success)
                else if (select != null) {
                    if (select == current.row.auth) toast(R.string.root_apn_no_change)
                    else pending = Edit(current, select)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = null
                message = issueLabel((e as? ApnFailure)?.issue ?: ApnIssue.PROVIDER)
            } finally {
                backedUp = AndroidApn.hasBackup(context)
                busy = false
            }
        }
    }

    Column(modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(color = colors.surface, shape = V2Shapes.Card) {
            Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp, top = 2.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Text(stringResource(R.string.root_apn_heading),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val row = state?.row
                        Text(
                            if (row == null) stringResource(R.string.root_apn_hint)
                            else stringResource(R.string.root_apn_details, simLabel(context, row.sim),
                                row.apn, stringResource(authLabel(row.auth))),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (busy || changing) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(onClick = { runApn() }) {
                            Icon(Icons.Rounded.Refresh, stringResource(R.string.root_apn_refresh), Modifier.size(21.dp))
                        }
                    }
                    IconButton(onClick = { openApn(context) }, enabled = !busy) {
                        Icon(Icons.Rounded.Settings, stringResource(R.string.root_apn_settings), Modifier.size(21.dp))
                    }
                }
                Text(stringResource(R.string.auto_apn_mobile_only), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < (306 * fontScale).dp
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        for (group in labels.indices.chunked(if (compact) 2 else 4)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                for (index in group) {
                                    Choice(
                                        stringResource(labels[index]), state?.row?.auth == index,
                                        !busy && !changing && !needsRestore,
                                        weight = if (index == 3 && !compact) 1.95f else 1f,
                                    ) { runApn(select = index) }
                                }
                            }
                        }
                    }
                }
                val enabled = automatic != null
                val canToggle = !busy && (enabled || (!changing && !needsRestore))
                Row(
                    Modifier.fillMaxWidth().toggleable(enabled, enabled = canToggle, role = Role.Switch) {
                        if (it) runApn(enableAuto = true) else AutoApn.select(context, null)
                    }.padding(start = 6.dp, end = 2.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(stringResource(R.string.auto_apn_title),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(if (enabled) R.string.auto_apn_on else R.string.auto_apn_off),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = enabled, onCheckedChange = null, enabled = canToggle)
                }
                if (waiting || automaticStatus != 0) {
                    val status = if (waiting && !changing && !needsRestore) R.string.auto_network_wait
                        else automaticStatus.takeIf { it != 0 } ?: R.string.auto_network_wait
                    Text(stringResource(status), Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (needsRestore && !changing) colors.error else colors.primary)
                }
                if (needsRestore && !changing) {
                    Text(stringResource(R.string.auto_apn_deferred), color = colors.error,
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { TunnelManager.scope.launch { AutoApn.retryRestore(context) } },
                        enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.auto_apn_retry))
                    }
                }
                if (message != 0) {
                    Text(stringResource(message), Modifier.padding(start = 6.dp, end = 4.dp, top = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                val current = state
                val original = current?.original
                if (backedUp && current == null && !changing && !needsRestore) {
                    TextButton(onClick = { runApn() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.root_backup_exists))
                    }
                }
                if (current != null && original != null && !changing && !needsRestore) {
                    TextButton(onClick = { pending = Edit(current, null) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.root_apn_restore, stringResource(authLabel(original))))
                    }
                }
            }
        }
    }

    consent?.let { checked ->
        AlertDialog(
            onDismissRequest = { consent = null },
            title = { Text(stringResource(R.string.auto_apn_question)) },
            text = { Text(stringResource(R.string.auto_apn_consent,
                simLabel(context, checked.row.sim), checked.row.apn)) },
            confirmButton = {
                TextButton(onClick = {
                    consent = null
                    AutoApn.select(context, checked)
                }) { Text(stringResource(R.string.auto_apn_enable)) }
            },
            dismissButton = {
                TextButton(onClick = { consent = null }) { Text(stringResource(R.string.root_cancel)) }
            },
        )
    }

    pending?.let { edit ->
        val row = edit.current.row
        val target = edit.target ?: requireNotNull(edit.current.original)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.root_apn_confirm)) },
            text = {
                Text(stringResource(R.string.root_apn_question, simLabel(context, row.sim), row.apn,
                    stringResource(authLabel(row.auth)), stringResource(authLabel(target))))
            },
            confirmButton = {
                TextButton(onClick = { pending = null; runApn(edit = edit) }) {
                    Text(stringResource(R.string.root_apn_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(stringResource(R.string.root_cancel)) }
            },
        )
    }
}
