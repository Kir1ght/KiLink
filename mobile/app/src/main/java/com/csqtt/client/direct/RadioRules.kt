package com.csqtt.client.direct

// No Android/VPN object is considered proof of a usable physical mobile connection.
internal enum class WifiAction { KEEP, TURN_OFF, RESTORE, RESPECT_USER }
internal fun wifiAction(policy: Boolean, cellularOnline: Boolean, wifiNetworkExists: Boolean,
                        airplane: Boolean, enabled: Boolean, owned: Boolean): WifiAction = when {
    airplane -> WifiAction.KEEP
    owned && enabled -> WifiAction.RESPECT_USER
    owned && (!policy || !cellularOnline || wifiNetworkExists) -> WifiAction.RESTORE
    !owned && policy && cellularOnline && !wifiNetworkExists && enabled -> WifiAction.TURN_OFF
    else -> WifiAction.KEEP
}
