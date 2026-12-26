package com.csqtt.client.direct

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.provider.Settings
import com.csqtt.client.vkRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class StartupEvent(val title: String) {
    BOOT("После перезагрузки"), OPEN("При открытии KiLink")
}

internal enum class StartupNetwork(val title: String) {
    ANY("Wi-Fi или мобильная сеть"), MOBILE("Только мобильная сеть"),
    WIFI("Любая сеть Wi-Fi"), NAMED("Конкретная сеть Wi-Fi")
}

internal data class StartupRule(
    val enabled: Boolean = false,
    val mode: Mode = Mode.VK,
    val network: StartupNetwork = StartupNetwork.ANY,
    val ssid: String = ""
) {
    fun matches(cellular: Boolean, name: String?, profile: NetworkRule): Boolean =
        enabled && profile != NetworkRule.BLOCK && when (network) {
            StartupNetwork.ANY -> true
            StartupNetwork.MOBILE -> cellular
            StartupNetwork.WIFI -> !cellular
            StartupNetwork.NAMED -> !cellular && validProfileName(ssid) && name == ssid
        }

    fun save(event: StartupEvent) {
        val key = "startup_${event.name}"
        Direct.prefs.edit().putBoolean(key, enabled).putString("${key}_mode", mode.name)
            .putString("${key}_network", network.name).putString("${key}_ssid", ssid).apply()
    }

    companion object {
        fun read(event: StartupEvent): StartupRule {
            val key = "startup_${event.name}"
            val prefs = Direct.prefs
            val mode = Mode.entries.find { it.name == prefs.getString("${key}_mode", null) }
            val network = StartupNetwork.entries.find { it.name == prefs.getString("${key}_network", null) }
            if (mode == null || network == null) return StartupRule()
            return StartupRule(prefs.getBoolean(key, false), mode, network, prefs.getString("${key}_ssid", "").orEmpty())
        }
    }
}

// Network handles may be reused after a reboot. Scope a manual stop to this boot.
internal object ManualStop {
    private const val HANDLE = "manual_stop_network"
    private const val BOOT = "manual_stop_boot"

    private fun boot(ctx: Context) = runCatching {
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    fun record(ctx: Context) {
        Direct.prefs.edit().putLong(HANDLE, ctx.physical()?.networkHandle ?: -1L)
            .putInt(BOOT, boot(ctx)).apply()
    }

    fun clear() = Direct.prefs.edit().remove(HANDLE).remove(BOOT).apply()

    fun blocked(ctx: Context, handle: Long): Boolean {
        val prefs = Direct.prefs
        val last = prefs.getLong(HANDLE, 0)
        if (last == 0L) return false
        val previous = prefs.getInt(BOOT, -1)
        val current = boot(ctx)
        if (previous >= 0 && current >= 0 && previous != current) {
            clear()
            return false
        }
        // An offline stop also suppresses the first network that comes back.
        if (last == -1L) prefs.edit().putLong(HANDLE, handle).apply()
        return last == -1L || last == handle
    }
}

internal object Startup {
    fun launcher(intent: Intent?): Boolean = intent?.action == Intent.ACTION_MAIN &&
        intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    fun trigger(context: Context, event: StartupEvent, done: () -> Unit = {}) {
        val ctx = context.applicationContext
        val rule = StartupRule.read(event)
        val generation = SessionSwitch.generation
        fun idle() = !Direct.active && !Direct.vkActive && SessionSwitch.askConsent.value == null
        if (!rule.enabled || !idle() || SessionSwitch.pending.value != null) {
            done()
            return
        }
        Direct.scope.launch(Dispatchers.Main) {
            try {
                // Keep the receiver alive only through service delivery, never through VPN setup.
                withTimeoutOrNull(8_000L) {
                    if (rule.mode != Mode.VK) Direct.catalog.ready.await()
                    if (VpnService.prepare(ctx) != null || TrafficProfile.needsReview(ctx)) return@withTimeoutOrNull
                    var route = ctx.vkRoute()
                    var remaining = if (event == StartupEvent.BOOT) 12 else 0
                    while (route == null && remaining-- > 0 && generation == SessionSwitch.generation) {
                        delay(400)
                        route = ctx.vkRoute()
                    }
                    val initial = route ?: return@withTimeoutOrNull
                    fun valid(): Boolean {
                        if (!idle() || StartupRule.read(event) != rule || ctx.vkRoute() != initial ||
                            ManualStop.blocked(ctx, initial.network.networkHandle)) return false
                        val name = if (rule.network == StartupNetwork.NAMED) ctx.profileSsid() else null
                        return rule.matches(initial.cellular, name, NetworkProfiles.current(ctx, initial.cellular))
                    }
                    if (generation != SessionSwitch.generation || !valid()) return@withTimeoutOrNull
                    SessionSwitch.request(ctx, rule.mode, auto = true, valid = ::valid)
                    val request = SessionSwitch.generation
                    SessionSwitch.pending.first { it == null }
                    if (request == SessionSwitch.generation && (Direct.active || Direct.vkActive)) {
                        Direct.changeMode(rule.mode)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                deviceEvent("startup_failed", "Автозапуск пропущен: проверьте сеть и разрешение VPN.", true)
            } finally {
                done()
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        Startup.trigger(context, StartupEvent.BOOT) { pending.finish() }
    }
}
