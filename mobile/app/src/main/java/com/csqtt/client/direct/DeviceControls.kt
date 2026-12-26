package com.csqtt.client.direct

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.provider.Settings
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import com.csqtt.client.LogLevel
import com.csqtt.client.root.RootAccess
import com.csqtt.client.vkRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Fixed local commands only. Never accept a command, address or package name from a profile. */
internal enum class DeviceOp { ROOT, DATA_ON, DATA_OFF, WIFI_ON, WIFI_OFF, IDLE_ADD, IDLE_REMOVE }
internal fun rootDeviceOp(op: DeviceOp, ctx: Context? = null, allow: () -> Boolean = { true }): Boolean {
    if (!RootAccess.allowed) return false
    return runCatching { RootAccess.operation { executeDeviceOp(op,ctx,allow) } }.getOrDefault(false)
}

private fun executeDeviceOp(op: DeviceOp, ctx: Context?, allow: () -> Boolean): Boolean {
    val cmd = when(op) {
        DeviceOp.ROOT -> "/system/bin/id -u"
        DeviceOp.DATA_ON -> "/system/bin/svc data enable"
        DeviceOp.DATA_OFF -> "/system/bin/svc data disable"
        DeviceOp.WIFI_ON -> "/system/bin/svc wifi enable"
        DeviceOp.WIFI_OFF -> "/system/bin/svc wifi disable"
        DeviceOp.IDLE_ADD, DeviceOp.IDLE_REMOVE -> {
            val pkg = ctx?.packageName ?: return false
            if (!pkg.matches(Regex("[a-zA-Z0-9_.]+"))) return false
            val sign = if (op == DeviceOp.IDLE_ADD) "+" else "-"
            "/system/bin/cmd deviceidle whitelist $sign$pkg"
        }
    }
    return try {
        // A root manager may show its approval dialog for seconds. Do not execute a
        // previously valid disable decision unless the physical route is STILL usable
        // after elevation. The child exits without making changes on EOF or timeout.
        val gated = op == DeviceOp.DATA_OFF || op == DeviceOp.WIFI_OFF || op == DeviceOp.DATA_ON || op == DeviceOp.WIFI_ON
        val gate = if (gated) "echo KIRI_READY; read -r ok || exit 75; [ \"\$ok\" = GO ] || exit 75; " else ""
        val p = ProcessBuilder("su", "-c", "test \"\$(/system/bin/id -u)\" = 0 || exit 77; " + gate + "exec $cmd")
            .redirectErrorStream(true).start()
        try {
            if (gated) {
                val reader = p.inputStream.bufferedReader()
                val deadline = android.os.SystemClock.elapsedRealtime() + 15000L
                var ready = false
                while (p.isAlive && android.os.SystemClock.elapsedRealtime() < deadline) {
                    if (reader.ready() && reader.readLine() == "KIRI_READY") { ready = true; break }
                    Thread.sleep(25)
                }
                if (!ready || !allow()) return false
                p.outputStream.write("GO\n".toByteArray())
                p.outputStream.flush()
            }
            p.outputStream.close()
            p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            runCatching { p.outputStream.close() }
            if (p.isAlive) p.destroyForcibly()
            p.inputStream.close()
        }
    } catch (_: Exception) { false }
}

internal fun deviceEvent(key: String, text: String, error: Boolean = false) =
    TunnelManager.updateLog("session_$key", text, if (error) 99 else 24, error, if (error) LogLevel.ERR else LogLevel.LOG)

internal object RadioPolicy {
    private const val OWNED = "ownedWifi"
    fun pending() = Direct.prefs.getBoolean(OWNED, false)
    private fun airplane(c: Context) =
        Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 1) != 0

    private fun action(c: Context, owned: Boolean = pending()): WifiAction {
        val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return WifiAction.KEEP
        val on = when (wm.wifiState) {
            WifiManager.WIFI_STATE_ENABLED -> true
            WifiManager.WIFI_STATE_DISABLED -> false
            else -> return WifiAction.KEEP
        }
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(c.vkRoute()?.network)
        val validMobile = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val attachedWifi = cm.allNetworks.any { val cap = cm.getNetworkCapabilities(it)
            cap?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) }
        return wifiAction(Direct.exclusive.value && !Direct.prefs.contains("ownedSim"),validMobile,
            attachedWifi,airplane(c),on,owned)
    }

    suspend fun reconcile(c: Context) {
        val step = action(c)
        if (step == WifiAction.KEEP) return
        val p = Direct.prefs
        if (step == WifiAction.RESPECT_USER) {
            check(p.edit().remove(OWNED).commit())
            // The user explicitly brought Wi-Fi back: do not switch it off again.
            Direct.setRadios(false)
            deviceEvent("wifi_manual", "[СЕТЬ] Wi-Fi включен вручную: автоматизация остановлена")
            return
        }
        val turnOn = step == WifiAction.RESTORE
        val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return
        if (action(c) != step) return
        if (!turnOn && !p.edit().putBoolean(OWNED, true).commit()) return
        if (!turnOn && action(c, owned = false) != step) {
            p.edit().remove(OWNED).commit()
            return
        }
        val sent = rootDeviceOp(if (turnOn) DeviceOp.WIFI_ON else DeviceOp.WIFI_OFF) {
            if (turnOn) action(c) == WifiAction.RESTORE else action(c, owned = false) == WifiAction.TURN_OFF
        }
        val target = if (turnOn) WifiManager.WIFI_STATE_ENABLED else WifiManager.WIFI_STATE_DISABLED
        for (i in 0..15) {
            if (wm.wifiState == target) {
                if (turnOn) check(p.edit().remove(OWNED).commit())
                Direct.dataStatus.value = if (turnOn) R.string.kl_wifi_restored else R.string.kl_wifi_suspended
                deviceEvent("wifi", "[СЕТЬ] " + c.getString(Direct.dataStatus.value))
                return
            }
            delay(250)
        }
        if (!turnOn && !sent && wm.wifiState == WifiManager.WIFI_STATE_ENABLED) p.edit().remove(OWNED).commit()
        Direct.setRadios(false)
        Direct.dataStatus.value = R.string.dx_data_error
        deviceEvent("wifi_fail","[СЕТЬ] Wi-Fi: изменение не подтверждено; проверьте системные переключатели",true)
    }
}

internal object BackgroundPolicy {
    private val lock = Mutex()
    const val OWNED = "ownedDozeExemption"
    fun exempt(c: Context) = c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)
    suspend fun set(c: Context, enable: Boolean): Boolean = lock.withLock {
        val p = Direct.prefs
        if (enable && exempt(c)) return@withLock true // pre-existing system/user exemption is never claimed
        if (!enable && !p.getBoolean(OWNED,false)) return@withLock false
        if (enable && !p.edit().putBoolean(OWNED,true).commit()) return@withLock false
        val sent = rootDeviceOp(if (enable) DeviceOp.IDLE_ADD else DeviceOp.IDLE_REMOVE,c)
        for (attempt in 0..7) {
            if (exempt(c) == enable) {
                if (!enable) check(p.edit().remove(OWNED).commit())
                deviceEvent("power",if (enable) "[ПИТАНИЕ] Исключение Doze подтверждено" else "[ПИТАНИЕ] Исключение Doze снято")
                return@withLock true
            }
            delay(250)
        }
        if (enable && !sent && !exempt(c)) p.edit().remove(OWNED).commit()
        deviceEvent("power_fail","[ПИТАНИЕ] Android не подтвердил изменение исключения Doze",true)
        false
    }
}

// A settings gesture is owned by the application, not by a composable which may disappear
// while Android shows the su dialog. All controls share one in-flight request.
internal object DeviceChanges {
    val busy = kotlinx.coroutines.flow.MutableStateFlow(false)
    val notice = kotlinx.coroutines.flow.MutableStateFlow("")
    val revision = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun request(c: Context, op: String) {
        if (!RootAccess.allowed || !busy.compareAndSet(false,true)) return
        val ctx = c.applicationContext
        Direct.scope.launch {
            try {
                val ok = if (op == "radios" || op == "data") {
                    if (MobileData.checkRoot()) {
                        Direct.setRadios(true,exclusiveMode = op == "radios")
                        Direct.watch(ctx).also { if (!it) Direct.setRadios(false) }
                    } else false
                } else BackgroundPolicy.set(ctx, op == "power")
                notice.value = if (ok) "" else "Изменение не подтверждено. Проверьте разрешение root и настройки Android."
                if (!ok) deviceEvent("control_error","[СИСТЕМА] Изменение не подтверждено",true)
            } catch (_: Exception) {
                notice.value = "Не удалось изменить настройку. Проверьте root."
            } finally {
                revision.value += 1
                busy.value = false
            }
        }
    }
}
