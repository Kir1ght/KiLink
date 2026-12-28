package com.csqtt.client.direct

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import com.csqtt.client.CsqttConstants
import com.csqtt.client.SettingsStore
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

        // Server overrides arrive only after VK connects. Check the local
        // allow-list before interrupting an existing Xray connection.
        suspend fun canStartVk(context: Context): Boolean {
            if (TrafficProfile.read(context).ruActive) return true
            val store = SettingsStore(context)
            if (!store.isWhitelist.first()) return true
            val transport = vkTransport(context)
            val selected = store.whitelistApps.first().split(',').toSet() - transport
            return installed(context, selected).isNotEmpty()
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
