package com.csqtt.client.direct

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import com.csqtt.client.CsqttConstants
import com.csqtt.client.SettingsStore
import com.csqtt.client.ServerRoutingRule
import kotlinx.coroutines.flow.first

internal data class AppSelection(val onlySelected: Boolean = false, val installed: Set<String> = emptySet()) {
    init { require(!onlySelected || installed.isNotEmpty()) }

    fun filter(builder: VpnService.Builder, owner: String) {
        if (onlySelected) installed.forEach { builder.addAllowedApplication(it) }
        else (installed + owner).forEach { builder.addDisallowedApplication(it) }
    }

    companion object {
        fun vkTransport(context: Context) = setOf(context.packageName,
            CsqttConstants.General.PACKAGE_VK, CsqttConstants.General.PACKAGE_VK_CALLS)

        // Keep the raw package set here: an empty server list means all applications,
        // whereas an empty local whitelist must stop the connection.
        suspend fun vkPackages(context: Context, policy: TrafficProfile, server: ServerRoutingRule?): Pair<Boolean,Set<String>> {
            if (server != null) return server.isWhite to server.packages.filter(String::isNotBlank).toSet()
            if (policy.ruActive) return false to emptySet()
            val store = SettingsStore(context)
            val white = store.isWhitelist.first()
            val packages = (if (white) store.whitelistApps else store.excludedApps).first()
            return white to packages.split(',').filter(String::isNotBlank).toSet()
        }

        // Server overrides arrive only after VK connects. Check the local
        // allow-list before interrupting an existing Xray connection.
        suspend fun canStartVk(context: Context): Boolean {
            val (white, selected) = vkPackages(context,TrafficProfile.read(context),null)
            return !white || installed(context, selected - vkTransport(context)).isNotEmpty()
        }

        suspend fun xray(context: Context): AppSelection {
            if (Direct.strict.value) return AppSelection()
            val policy = TrafficProfile.read(context)
            if (!policy.enabled || policy.ruActive) return AppSelection()
            val store = SettingsStore(context)
            val white = store.isWhitelist.first()
            val packages = (if (white) store.whitelistApps else store.excludedApps).first()
            return AppSelection(white, installed(context, packages.split(',')))
        }

        private fun installed(context: Context, packages: Collection<String>) =
            packages.mapNotNullTo(mutableSetOf()) { name ->
                if (name.isBlank()) return@mapNotNullTo null
                try {
                    val uid = context.packageManager.getApplicationInfo(name,0).uid
                    if (uid == android.os.Process.myUid()) null else name
                } catch (_: PackageManager.NameNotFoundException) { null }
            }
    }
}
