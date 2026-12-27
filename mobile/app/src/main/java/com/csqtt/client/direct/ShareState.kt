package com.csqtt.client.direct

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import com.csqtt.client.TunnelManager

/** The companion also verifies its own default VPN before opening each remote socket. */
class ShareState : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        ctx.enforceCallingPermission("com.kilink.next.permission.SHARE", "KiLink Share")
        if (method != "ready" && method != "diagnose") return null
        val ready = (method == "diagnose" || Direct.prefs.getBoolean("share_enabled",false)) &&
            SessionSwitch.pending.value == null && (
            Direct.status.value.stage == Stage.ONLINE ||
            (TunnelManager.running.value && TunnelManager.vpnReady.value && !TunnelManager.stopping.value &&
                !TunnelManager.autoPausedForWifi.value))
        return Bundle().apply { putBoolean("ready", ready) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
