package com.csqtt.client.direct

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.Toast
import com.csqtt.client.BuildConfig
import com.csqtt.client.R
import com.csqtt.client.TunVpnService
import com.csqtt.client.TunnelManager
import com.csqtt.client.SettingsStore
import com.csqtt.client.vkRoute
import com.csqtt.client.root.RootAccess
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

internal enum class Mode { VK, MANUAL, AUTO }
internal enum class Stage { OFF, STARTING, WAIT, SELECTING, VERIFY, ONLINE, BLOCKED, FAILED }
internal data class Status(val stage: Stage = Stage.OFF, val node: Node? = null, val delay: Int? = null) {
    val active get() = stage != Stage.OFF && stage != Stage.FAILED
    val caption get() = when(stage) {
        Stage.OFF -> R.string.dx_off
        Stage.STARTING -> R.string.dx_start
        Stage.WAIT -> R.string.dx_wait
        Stage.SELECTING -> R.string.dx_find
        Stage.VERIFY -> R.string.dx_verify
        Stage.ONLINE -> R.string.dx_online
        Stage.BLOCKED -> R.string.dx_blocked
        Stage.FAILED -> R.string.dx_failed
    }
}

internal fun Context.physical(): Network? = runCatching {
    val manager = getSystemService(ConnectivityManager::class.java)
    fun eligible(n: Network): Boolean {
        val c = manager.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }
    val net = manager.activeNetwork
    if (net != null && eligible(net)) net else {
        // Only use public APIs. An active VPN may temporarily replace activeNetwork.
        manager.allNetworks.filter(::eligible).maxByOrNull { n ->
            val c = manager.getNetworkCapabilities(n)
            (if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) 4 else 0) +
                (if (c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) 2 else 0)
        }
    }
}.getOrNull()

internal fun Context.goodWifi(): Network? = runCatching {
    val n = vkRoute()?.takeUnless { it.cellular }?.network ?: return@runCatching null
    val caps = getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(n) ?: return@runCatching null
    n.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) }
}.getOrNull()

internal fun clearLegacyTunnelState(ctx: Context) {
    val prefs = ctx.getSharedPreferences("direct-vpn-3", Context.MODE_PRIVATE)
    val paused = prefs.getBoolean("paused_tun", false)
    prefs.edit().apply {
        if (paused || prefs.getBoolean("xray_root", false)) putBoolean("active", false)
        if (paused) putLong("manual_stop_network", ctx.physical()?.networkHandle ?: -1L)
        remove("paused_tun").remove("hold_after_stop").remove("xray_root").remove("offer_xray_root")
        remove("per_app_enabled").remove("per_app_node").remove("per_app_packages")
        remove("share_enabled")
    }.apply()
    ctx.getSharedPreferences("network_backend", Context.MODE_PRIVATE).edit().remove("root_tun").apply()
}

internal object Direct {
    val SWAP = "${BuildConfig.APPLICATION_ID}.SWAP"
    val switchWifi = MutableStateFlow<Mode?>(null)
    val allowGap = MutableStateFlow(false)
    val backend = MutableStateFlow(Mode.AUTO)
    val START = "${BuildConfig.APPLICATION_ID}.XRAY_START"
    val STOP = "${BuildConfig.APPLICATION_ID}.XRAY_STOP"
    val OPEN = "${BuildConfig.APPLICATION_ID}.XRAY_OPEN"
    val OPEN_TILE = "${BuildConfig.APPLICATION_ID}.OPEN_TILE"
    const val TILE_MODE = "tile_mode"
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mode = MutableStateFlow(Mode.VK)
    val home = MutableStateFlow(HomeLayout())
    val status = MutableStateFlow(Status())
    val selected = MutableStateFlow("")
    val autoWifi = MutableStateFlow<Mode?>(null)
    val autoPolicy = MutableStateFlow(AutoPolicy())
    val strict = MutableStateFlow(false)
    val dataWifi = MutableStateFlow(false)
    val exclusive = MutableStateFlow(false)
    val autoUpdate = MutableStateFlow(false)
    val dataStatus = MutableStateFlow(0)
    lateinit var catalog: Catalog
        private set
    private lateinit var ctx: android.app.Application
    val prefs get() = ctx.getSharedPreferences("direct-vpn-3",Context.MODE_PRIVATE)
    val active get() = status.value.active
    val vkActive get() = TunnelManager.running.value || TunnelManager.starting.value ||
        TunnelManager.autoPausedForWifi.value || TunnelManager.stopping.value

    fun initialize(context: Context) {
        ctx = context.applicationContext as android.app.Application
        RootAccess.initialize()
        catalog = Catalog(ctx)
        clearLegacyTunnelState(ctx)
        reloadPreferences()
        observePreferences()
    }

    fun reloadPreferences() {
        home.value = HomeLayout.read(prefs.getString("mode_order","").orEmpty(),
            prefs.getStringSet("hidden_modes",emptySet()).orEmpty(),
            prefs.getBoolean("compact_modes",false),prefs.getBoolean("first_mode",false))
        mode.value = home.value.initial(Mode.entries.getOrNull(prefs.getInt("mode",0)) ?: Mode.VK)
        backend.value = if (prefs.getBoolean("fast",true)) Mode.AUTO else Mode.MANUAL
        allowGap.value = prefs.getBoolean("gap_consent",false)
        selected.value = prefs.getString("node","").orEmpty()
        autoWifi.value = if (!prefs.getBoolean("wifi",false)) null
            else if (prefs.getBoolean("wifi_manual",false)) Mode.MANUAL else Mode.AUTO
        autoPolicy.value = AutoPolicy.read(prefs)
        dataWifi.value = RootAccess.allowed && prefs.getBoolean("data",false)
        exclusive.value = dataWifi.value && prefs.getBoolean("exclusiveRadios",false)
        autoUpdate.value = prefs.getBoolean("updates",false)
        strict.value = prefs.getBoolean("strict_xray",false)
    }

    private fun observePreferences() {
        scope.launch(Dispatchers.Main) {
            SettingsStore(ctx).vkWifi.distinctUntilChanged().collect { action ->
                val old = switchWifi.value
                switchWifi.value = action.target
                if (old != null && old != action.target) SessionSwitch.cancelAuto(ctx)
                if (old != switchWifi.value) watch(ctx)
            }
        }
        deviceEvent("app_start","[КЛИЕНТ] Запуск · выбранный режим: " + when (mode.value) {
            Mode.VK -> "VK"; Mode.MANUAL -> "Direct"; Mode.AUTO -> "Auto"
        })
        scope.launch {
            catalog.ready.await()
            if (autoUpdate.value) catalog.renewOld()
        }
    }

    fun openDirect() {
        if (active) changeMode(backend.value)
        else if (mode.value == Mode.VK) changeMode(if (prefs.getBoolean("fast",true)) Mode.AUTO else Mode.MANUAL)
    }
    fun layout(value: HomeLayout) {
        home.value = value
        prefs.edit().putString("mode_order",value.order.joinToString(",") { it.name })
            .putStringSet("hidden_modes",value.hidden.map { it.name }.toSet())
            .putBoolean("compact_modes",value.compact).putBoolean("first_mode",value.firstOnLaunch).apply()
        if (mode.value in value.hidden) changeMode(value.visible.first())
    }
    fun changeMode(value: Mode) {
        if (mode.value != value) deviceEvent("mode", "[РЕЖИМ] " + when(value) {
            Mode.VK -> "VK"; Mode.MANUAL -> "Direct"; Mode.AUTO -> "Auto"
        })
        mode.value = value
        prefs.edit().putInt("mode",value.ordinal).apply()
    }
    fun consent() {
        allowGap.value = true
        prefs.edit().putBoolean("gap_consent",true).apply()
    }
    fun select(node: Node) {
        selected.value = node.key
        prefs.edit().putString("node",node.key).apply()
    }
    fun nodes() = catalog.groups.value.flatMap { it.nodes }.distinctBy { it.key }
    fun available(mode: Mode) = availableNodes(mode,nodes(),selected.value,autoPolicy.value)
    fun toast(id: Int) { scope.launch(Dispatchers.Main) { Toast.makeText(ctx,id,Toast.LENGTH_LONG).show() } }

    fun connect(context: Context, fast: Boolean = mode.value == Mode.AUTO) {
        val target = if (fast) Mode.AUTO else Mode.MANUAL
        if (available(target).isEmpty()) { toast(if (fast) R.string.auto_empty else R.string.manual_empty); return }
        if (android.net.VpnService.prepare(context) != null) { deviceEvent("permission","[XRAY] Требуется разрешение Android VPN"); toast(R.string.dx_permission); return }
        SessionSwitch.request(context,target)
    }
    fun setStrict(value: Boolean): Boolean {
        if (active || vkActive || SessionSwitch.pending.value != null) return false
        prefs.edit().putBoolean("strict_xray",value).apply()
        strict.value = value
        return true
    }
    fun stop(context: Context) {
        val command = SessionSwitch.stopCommand(context)
        runCatching { context.startService(command) }
            .onFailure { toast(R.string.dx_fgs_error) }
    }

    fun setRadios(enabled: Boolean, exclusiveMode: Boolean = false) {
        if (enabled && !RootAccess.allowed) return
        dataWifi.value = enabled
        exclusive.value = enabled && exclusiveMode
        prefs.edit().putBoolean("data",enabled).putBoolean("exclusiveRadios",exclusive.value)
            .putBoolean("restore_radios",true).apply()
    }
    val radioWork get() = RootAccess.allowed &&
        (dataWifi.value || (prefs.getBoolean("restore_radios",false) &&
            (prefs.contains("ownedSim") || RadioPolicy.pending())))
    fun watch(context: Context): Boolean {
        if (switchWifi.value == null && autoWifi.value == null && !NetworkProfiles.enabled() && !radioWork && !WifiWatcher.running) return true
        return runCatching { checkNotNull(context.startForegroundService(Intent(context,WifiWatcher::class.java))) }
            .onFailure {
                deviceEvent("watch_error","[СЕТЬ] Android не разрешил запуск службы управления сетями",true)
                toast(R.string.dx_fgs_error)
            }.isSuccess
    }
}
