package com.csqtt.client.direct

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import com.csqtt.client.CsqttConstants

private const val DNS_KEY = "link_dns"
private const val MTU_KEY = "link_mtu"
private const val MIN_MTU = CsqttConstants.Vpn.DEFAULT_MTU
private const val MAX_MTU = CsqttConstants.Vpn.MAX_MTU
private const val OVERHEAD = 120

internal object LinkOptions {
    const val ADAPTIVE = "adaptive"
    val presets = mapOf(
        "Cloudflare" to "1.1.1.1, 1.0.0.1",
        "Quad9" to "9.9.9.9, 149.112.112.112",
        "Google" to "8.8.8.8, 8.8.4.4"
    )

    val savedDns get() = Direct.prefs.getString(DNS_KEY, null).orEmpty()
    val savedMtu get() = Direct.prefs.getString(MTU_KEY, null).orEmpty().let {
        if (it.toIntOrNull() in (MAX_MTU + 1)..1500) MAX_MTU.toString() else it
    }

    // Parse literals only: validation must never trigger a resolver lookup.
    fun addresses(input: String): List<String>? {
        val servers = input.split(',').map { it.trim() }
        if (servers.size !in 1..2) return null
        for (server in servers) {
            val parts = server.split('.')
            if (parts.size != 4 || parts.any {
                    it.length !in 1..3 || it.any { c -> c !in '0'..'9' } ||
                        (it.length > 1 && it.startsWith('0')) || it.toInt() > 255
                }) return null
            val first = parts.first().toInt()
            if (first !in 1..223 || first == 127) return null
        }
        return servers.distinct()
    }

    /** Only for Android VpnService.Builder. */
    fun dns(defaults: List<String>): List<String> = addresses(savedDns) ?: defaults

    fun manual(input: String): Int? = input.takeIf { it.length == 4 && it.all { c -> c in '0'..'9' } }
        ?.toInt()?.takeIf { it in MIN_MTU..MAX_MTU }

    fun resolveMtu(setting: String, default: Int, physicalMtu: Int?): Int {
        val ceiling = default.coerceIn(MIN_MTU,MAX_MTU)
        if (setting == ADAPTIVE && physicalMtu != null && physicalMtu > 0)
            return (physicalMtu - OVERHEAD).coerceIn(MIN_MTU,ceiling)
        return manual(setting)?.coerceAtMost(ceiling) ?: MIN_MTU
    }

    fun mtu(context: Context, default: Int): Int {
        val setting = savedMtu
        val physicalMtu = if (setting == ADAPTIVE && Build.VERSION.SDK_INT >= 29) {
            runCatching {
                val network = context.physical() ?: return@runCatching null
                context.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(network)?.mtu
            }.getOrNull()
        } else null
        return resolveMtu(setting, default, physicalMtu)
    }

    fun save(dns: String, mtu: String): Boolean {
        if (Direct.active || Direct.vkActive || SessionSwitch.pending.value != null) return false
        val servers = if (dns.isEmpty()) null else addresses(dns)?.joinToString(", ") ?: return false
        if (mtu.isNotEmpty() && mtu != ADAPTIVE && manual(mtu) == null) return false
        Direct.prefs.edit().putString(DNS_KEY, servers).putString(MTU_KEY, mtu.ifEmpty { null }).apply()
        return true
    }
}
