package com.csqtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.os.Build

internal data class VkRoute(val network: Network, val link: Int, val cellular: Boolean)

/** Snapshot both sides of the probe. VALIDATED only describes Android's own test. */
internal fun Context.vkRoute(): VkRoute? = runCatching {
    val cm = getSystemService(ConnectivityManager::class.java)
    val n = cm.activeNetwork ?: return null
    val c = cm.getNetworkCapabilities(n) ?: return null
    val lp = cm.getLinkProperties(n) ?: return null
    val mobile = c.hasTransport(Caps.TRANSPORT_CELLULAR)
    if (!c.hasCapability(Caps.NET_CAPABILITY_INTERNET) ||
        !c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN) ||
        c.hasCapability(Caps.NET_CAPABILITY_CAPTIVE_PORTAL) ||
        (!mobile && !c.hasTransport(Caps.TRANSPORT_WIFI)) ||
        (Build.VERSION.SDK_INT >= 28 && !c.hasCapability(Caps.NET_CAPABILITY_NOT_SUSPENDED)) ||
        lp.routes.none { it.isDefaultRoute } || n != cm.activeNetwork) return null
    VkRoute(n, listOf(lp.interfaceName, lp.linkAddresses, lp.routes, lp.dnsServers).hashCode(), mobile)
}.getOrNull()

internal class RoutePermit<T>(private val ttl: Long = 8_000L) {
    private var verified: T? = null
    private var time = 0L
    private var failed: T? = null
    private var failures = 0
    private var missed = 0

    @Synchronized fun rejected(route: T?) {
        verified = null
        failures = if (route == failed) failures + 1 else 1
        failed = route
    }

    @Synchronized fun reset() {
        verified = null
        failed = null
        failures = 0
        missed = 0
    }

    // Three native route failures despite a working JVM probe: wait for a
    // different route, an actual outage/recovery, or an explicit new session.
    @Synchronized fun offline() {
        verified = null
        if (++missed >= 2) reset()
    }

    @Synchronized fun issue(route: T?, now: Long): Boolean {
        missed = 0
        if (route == null || route != failed) reset()
        if (route == null || failures >= 3) return false
        verified = route
        time = now
        return true
    }

    @Synchronized fun consume(current: T?, now: Long): Boolean {
        val ok = current != null && verified == current && now - time in 0..ttl
        verified = null
        return ok
    }
}
