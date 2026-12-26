package com.csqtt.client.root

import com.csqtt.client.dataEnabledOrNull
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import com.csqtt.client.TunnelManager
import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.SessionSwitch
import com.csqtt.client.vkRoute
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private class PrivateHistory(private val prefs: SharedPreferences) : AuthHistory {
    override fun original(key: String) = if (prefs.contains(key)) prefs.getInt(key, -2) else null
    override fun store(key: String, auth: Int?): Boolean {
        val edit = prefs.edit()
        if (auth == null) edit.remove(key) else edit.putInt(key, auth)
        return edit.commit()
    }
}

private fun dataSim(): DataSim {
    val id = SubscriptionManager.getDefaultDataSubscriptionId()
    val slot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) SubscriptionManager.getSlotIndex(id) else null
    return DataSim(id, slot)
}

private fun runContent(command: String): String {
    val guard = "test \"\$(/system/bin/id -u)\" = 0 || exit 77; echo FOCSQ_UID_OK; exec "
    val process = try {
        ProcessBuilder("su", "-c", guard + command).redirectErrorStream(true).start()
    } catch (_: IOException) {
        throw ApnFailure(ApnIssue.ROOT)
    }
    try {
        process.outputStream.close()
        if (!process.waitFor(25, TimeUnit.SECONDS)) throw ApnFailure(ApnIssue.TIMEOUT)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if ("FOCSQ_UID_OK" !in output) throw ApnFailure(ApnIssue.ROOT)
        if (process.exitValue() != 0 || output.contains("Exception") ||
            output.contains("Error while accessing") || output.contains("Permission Denial")) {
            throw ApnFailure(ApnIssue.PROVIDER)
        }
        return output.substringAfter("FOCSQ_UID_OK").trim()
    } finally {
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }
}

internal interface ApnAccess {
    suspend fun inspect(context: Context): ApnState
    suspend fun apply(
        context: Context, expected: ApnState, auth: Int?, permit: () -> Boolean = { true }
    ): ApnState
}

internal object AndroidApn : ApnAccess {
    private val lock = Mutex()
    // Use the live backend, never the tab being viewed. Fail closed on unknown
    // connectivity or SIM state, including during recovery of a saved trial.
    fun writable(context: Context, sim: Int = SubscriptionManager.getDefaultDataSubscriptionId()) = runCatching {
        if (!RootAccess.allowed || sim < 0 || sim != SubscriptionManager.getDefaultDataSubscriptionId() ||
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 1) != 0) return false
        val route = context.vkRoute() ?: return false
        val caps = context.getSystemService(ConnectivityManager::class.java)
            .getNetworkCapabilities(route.network) ?: return false
        apnSessionAllowed(TunnelManager.running.value, TunnelManager.stopping.value,
            TunnelManager.autoPausedForWifi.value, Direct.active, SessionSwitch.pending.value != null,
            route.cellular, caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim).dataEnabledOrNull() == true)
    }.getOrDefault(false)
    fun hasBackup(context: Context): Boolean =
        context.getSharedPreferences("apn_original", Context.MODE_PRIVATE).all.isNotEmpty()

    private fun controller(context: Context) = ApnController(
        ::dataSim, ::runContent, PrivateHistory(context.getSharedPreferences("apn_original", Context.MODE_PRIVATE))
    )

    override suspend fun inspect(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock { RootAccess.operation { controller(context).inspect() } }
    }

    override suspend fun apply(
        context: Context, expected: ApnState, auth: Int?, permit: () -> Boolean
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            RootAccess.operation {
                if (!writable(context, expected.row.sim.id)) throw ApnFailure(ApnIssue.CHANGED)
                controller(context).apply(expected, auth) { permit() && writable(context, expected.row.sim.id) }
            }
        }
    }
}
