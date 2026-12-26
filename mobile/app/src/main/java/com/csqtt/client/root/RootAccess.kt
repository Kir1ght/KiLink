package com.csqtt.client.root

import android.content.Context
import com.csqtt.client.direct.DeviceChanges
import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.SessionSwitch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local device only. SSH credentials and server administration are independent. */
internal object RootAccess {
    private const val KEY = "device_root_opt_in"
    private val state = MutableStateFlow(false)
    val enabled = state.asStateFlow()
    val allowed get() = state.value
    private var operations = 0

    fun initialize() {
        state.value = Direct.prefs.getBoolean(KEY,false)
    }

    // A settings change cannot race a privileged command waiting for KernelSU.
    fun <T> operation(block: () -> T): T {
        synchronized(this) {
            check(allowed)
            operations++
        }
        try {
            return block()
        } finally {
            synchronized(this) { operations-- }
        }
    }

    @Synchronized fun set(context: Context, value: Boolean): Boolean {
        if (allowed == value) return true
        if (operations != 0 || DeviceChanges.busy.value || AutoApn.busy.value ||
            SessionSwitch.pending.value != null || Direct.active || Direct.vkActive) return false
        // Never arm an old APN trial or radio policy merely by revealing these controls.
        // Keep backups, pending restoration records and external system settings intact.
        AutoApn.select(context,null)
        Direct.setRadios(false)
        Direct.prefs.edit().putBoolean(KEY,value).putBoolean("restore_radios",false).apply()
        state.value = value
        return true
    }
}
