package com.csqtt.client.direct

import com.csqtt.client.dataEnabledOrNull
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.vkRoute
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal enum class DataAction { NONE, DISABLE, RESTORE, RELEASE, OTHER_SIM }

internal fun dataAction(enabled: Boolean, wifi: Boolean, airplane: Boolean, mobileEnabled: Boolean,
                        sim: Int, owned: Int?): DataAction = when {
    airplane || sim < 0 -> DataAction.NONE
    owned != null && owned != sim -> DataAction.OTHER_SIM
    owned != null && (!enabled || !wifi) -> if (mobileEnabled) DataAction.RELEASE else DataAction.RESTORE
    owned == null && enabled && wifi && mobileEnabled -> DataAction.DISABLE
    else -> DataAction.NONE
}

internal object MobileData {
    fun checkRoot(): Boolean = rootDeviceOp(DeviceOp.ROOT)
    private fun airplane(ctx: Context) =
        Settings.Global.getInt(ctx.contentResolver,Settings.Global.AIRPLANE_MODE_ON,1) != 0

    suspend fun reconcile(ctx: Context, wifi: Network?) {
        val prefs = Direct.prefs
        val owned = prefs.getInt("ownedSim",-1).takeIf { it >= 0 }
        if (!Direct.dataWifi.value && owned == null) return
        val sim = SubscriptionManager.getDefaultDataSubscriptionId()
        if (sim < 0 || airplane(ctx)) return
        val phone = ctx.getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim)
        fun enabled() = checkNotNull(phone.dataEnabledOrNull())
        if (owned == sim && Direct.dataWifi.value && wifi != null && enabled()) {
            check(prefs.edit().remove("ownedSim").commit())
            Direct.setRadios(false)
            deviceEvent("data_manual", "[СЕТЬ] Мобильные данные включены вручную: автоматизация остановлена")
            return
        }
        val action = dataAction(Direct.dataWifi.value,wifi != null,false,enabled(),sim,owned)
        when(action) {
            DataAction.NONE -> return
            DataAction.OTHER_SIM -> { Direct.dataStatus.value = R.string.dx_other_sim; return }
            DataAction.RELEASE -> {
                prefs.edit().remove("ownedSim").commit()
                Direct.dataStatus.value = 0
                return
            }
            else -> Unit
        }
        val enable = action == DataAction.RESTORE
        if (!enable && RadioPolicy.pending()) return
        check(ctx.goodWifi() == wifi && !airplane(ctx) && SubscriptionManager.getDefaultDataSubscriptionId() == sim)
        if (!enable) {
            check(Direct.dataWifi.value && enabled() && wifi != null)
            check(prefs.edit().putInt("ownedSim",sim).commit())
        }
        val result = rootDeviceOp(if (enable) DeviceOp.DATA_ON else DeviceOp.DATA_OFF) {
            !airplane(ctx) && SubscriptionManager.getDefaultDataSubscriptionId() == sim &&
                if (enable) prefs.getInt("ownedSim",-1) == sim && (!Direct.dataWifi.value || ctx.goodWifi() == null)
                else Direct.dataWifi.value && wifi != null && ctx.goodWifi() == wifi && !RadioPolicy.pending() && enabled()
        }
        for (i in 0 until 8) {
            if (enabled() == enable) {
                if (enable) prefs.edit().remove("ownedSim").commit()
                Direct.dataStatus.value = if (enable) R.string.dx_resumed else R.string.dx_suspended
                deviceEvent("cell","[СЕТЬ] " + ctx.getString(Direct.dataStatus.value))
                return
            }
            delay(300)
        }
        if (!enable && enabled()) prefs.edit().remove("ownedSim").commit()
        if (!result || enabled() != enable) {
            Direct.dataStatus.value = R.string.dx_data_error
            if (!enable) {
                Direct.setRadios(false)
            }
        }
    }
}

class WifiWatcher : Service() {
    companion object { @Volatile var running = false; private set }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val manager get() = getSystemService(ConnectivityManager::class.java)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { updates.trySend(Unit) }
        override fun onLost(network: Network) { updates.trySend(Unit) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { updates.trySend(Unit) }
    }
    private var last: Network? = null
    private var lastMobile: Network? = null
    private fun validatedMobile(network: Network): Boolean = runCatching {
        val caps = manager.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }.getOrDefault(false)
    private var mobileVk: Pair<Int, Long>? = null
    private var returnedOn: Network? = null
    private val defaults = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { updates.trySend(Unit) }
        override fun onLost(network: Network) { updates.trySend(Unit) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { updates.trySend(Unit) }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        startForeground(414,directNotification(getString(R.string.dx_watch_info),true))
        runCatching {
            val physical = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            manager.registerNetworkCallback(physical, callback)
            manager.registerDefaultNetworkCallback(defaults)
        }
        scope.launch {
            Direct.catalog.ready.await()
            val settings = SettingsStore(applicationContext)
            while (isActive) {
                withTimeoutOrNull(60000L) { updates.receive() }
                val generation = SessionSwitch.generation
                val route = vkRoute()
                val net = goodWifi()
                delay(if (net == null) 1400L else 3200L)
                if (route != vkRoute() || net != goodWifi()) { updates.trySend(Unit); continue }
                try {
                    if (Direct.radioWork && (Direct.exclusive.value || RadioPolicy.pending()))
                        RadioPolicy.reconcile(this@WifiWatcher)
                    if (Direct.radioWork) MobileData.reconcile(this@WifiWatcher,goodWifi())
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { Direct.dataStatus.value = R.string.dx_data_error }
                val profile = settings.activeProfile.first()
                val policy = settings.vkWifi.first()
                withContext(Dispatchers.Main) {
                    if (generation != SessionSwitch.generation || route != vkRoute() ||
                        SessionSwitch.pending.value != null) return@withContext
                    if (!Direct.vkActive || policy.target == null) mobileVk = null
                    if (SessionSwitch.returnProfile == null) returnedOn = null
                    val cellular = route?.cellular == true
                    val network = if (cellular) route?.network else net?.takeIf { it == route?.network }
                    val rule = if (network == null) NetworkRule.DEFAULT
                        else NetworkProfiles.current(this@WifiWatcher, cellular)
                    fun stopped(n: Network) = ManualStop.blocked(this@WifiWatcher, n.networkHandle)
                    if (route?.cellular == true) {
                        last = null
                        if (policy.target != null && TunnelManager.running.value) mobileVk = profile to generation
                        if (rule != NetworkRule.BLOCK && !stopped(route.network) &&
                            policy.target != null && returnedOn != route.network && Direct.active && Direct.backend.value == policy.target &&
                            SessionSwitch.returnProfile == profile && !SessionSwitch.protected) {
                            returnedOn = route.network
                            SessionSwitch.request(this@WifiWatcher,Mode.VK,auto = true) {
                                Direct.switchWifi.value == policy.target && vkRoute() == route && SessionSwitch.returnProfile == profile &&
                                    !stopped(route.network) && NetworkProfiles.current(this@WifiWatcher,true) != NetworkRule.BLOCK
                            }
                        }
                    }
                    if (net != null) {
                        returnedOn = null
                        lastMobile = null
                    }
                    if (network == null || network == (if (cellular) lastMobile else last)) return@withContext
                    fun idle() = rule.idleTarget(if (cellular) null else Direct.autoWifi.value)
                    val action = rule.start(idle(), policy, !cellular && mobileVk == (profile to generation),
                        Direct.vkActive, Direct.active, stopped(network), SessionSwitch.protected)
                    if (action == WifiStart.NONE) return@withContext
                    val replace = action == WifiStart.REPLACE
                    val target = (if (replace) policy.target else idle()) ?: return@withContext
                    fun valid() = vkRoute() == route && !stopped(network) &&
                        (if (cellular) validatedMobile(network) else goodWifi() == network) &&
                        NetworkProfiles.current(this@WifiWatcher, cellular) == rule &&
                        (if (replace) Direct.switchWifi.value else idle()) == target
                    if (!valid() || Direct.available(target).isEmpty() || (replace && !Direct.allowGap.value) ||
                        android.net.VpnService.prepare(this@WifiWatcher) != null) return@withContext
                    if (cellular) lastMobile = network else last = network
                    SessionSwitch.request(this@WifiWatcher,target,true,if (replace) profile else null) {
                        valid()
                    }
                }
                if (Direct.switchWifi.value == null && Direct.autoWifi.value == null && !Direct.radioWork && !NetworkProfiles.enabled()) {
                    stopSelf()
                    break
                }
            }
        }
    }
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        updates.trySend(Unit)
        return START_STICKY
    }
    override fun onDestroy() {
        running = false
        scope.cancel()
        runCatching { manager.unregisterNetworkCallback(defaults) }
        runCatching { manager.unregisterNetworkCallback(callback) }
        super.onDestroy()
    }
}
