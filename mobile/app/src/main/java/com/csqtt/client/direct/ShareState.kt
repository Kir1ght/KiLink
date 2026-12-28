package com.csqtt.client.direct

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import com.csqtt.client.TunnelManager
import android.content.res.Configuration
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.SettingsStore
import com.csqtt.client.ui.v2.design.SurfaceTokens
import com.csqtt.client.ui.v2.design.themeColors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** The companion also verifies its own default VPN before opening each remote socket. */
class ShareState : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        ctx.enforceCallingPermission("com.kilink.next.permission.SHARE", "KiLink Share")
        if (method == "appearance") {
            val choice = runBlocking { SettingsStore(ctx).appearance.first() }
            val night = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val colors = ctx.themeColors(choice, night == Configuration.UI_MODE_NIGHT_YES)
            val tokens = SurfaceTokens(choice, colors)
            return Bundle().apply {
                putInt("canvas", colors.canvas.toArgb())
                putInt("surface", tokens.card.toArgb())
                putInt("elevated", colors.surfaceElevated.toArgb())
                putInt("border", colors.borderSubtle.toArgb())
                putInt("accent", colors.accent.toArgb())
                putInt("ink", colors.onAccent.toArgb())
                putInt("text", colors.textPrimary.toArgb())
                putInt("secondary", colors.textSecondary.toArgb())
                putFloat("radius", tokens.cornerRadius.value)
                putBoolean("glass", tokens.glass)
                putBoolean("dark", colors.dark)
            }
        }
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
