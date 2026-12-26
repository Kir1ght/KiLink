package com.csqtt.client.root

internal const val APN_TRIAL_MS = 60_000L
internal const val APN_OUTAGE_MS = 15_000L
internal const val APN_COOLDOWN_MS = 300_000L

internal val ApnRow.recoveryKey: String
    get() = "$backupKey|$edited|$types"

internal fun alternateAuth(current: Int): Int? = when (current) {
    0 -> 1
    1 -> 0
    else -> null
}

internal fun canTryApn(now: Long, lastAttempt: Long): Boolean =
    lastAttempt == 0L || now - lastAttempt >= APN_COOLDOWN_MS

internal fun apnSessionAllowed(
    vkRunning: Boolean, stopping: Boolean, paused: Boolean, xray: Boolean,
    switching: Boolean, cellular: Boolean, wifi: Boolean, dataEnabled: Boolean,
) = vkRunning && !stopping && !paused && !xray && !switching && cellular && !wifi && dataEnabled

internal fun canUndoTrial(row: ApnRow, key: String, previous: Int): Boolean =
    row.recoveryKey == key && alternateAuth(previous) == row.auth

internal fun recoveryDelayMs(failures: Int): Long = when (failures) {
    0, 1 -> 2_000L
    2 -> 4_000L
    3 -> 8_000L
    else -> 15_000L
}

// A pause, a single failed worker and a disabled radio are not evidence of an APN fault.
internal class MobileRecoveryPolicy {
    private var workingSim: Int? = null
    private var firstFailure: Long? = null
    private var failures = 0
    private var tried = false

    @Synchronized
    fun connected(sim: Int?) {
        workingSim = sim?.takeIf { it >= 0 }
        tried = false
        resetEvidence()
    }

    @Synchronized
    fun resetEvidence() {
        firstFailure = null
        failures = 0
    }

    @Synchronized
    fun matches(sim: Int) = workingSim == sim

    @Synchronized
    fun failed(now: Long, sim: Int, eligible: Boolean): Boolean {
        if (!eligible || !matches(sim) || tried) {
            resetEvidence()
            return false
        }
        val since = firstFailure ?: now.also { firstFailure = it }
        failures++
        if (failures < 3 || now - since < APN_OUTAGE_MS) return false
        tried = true
        return true
    }

    @Synchronized fun nextDelay(normal: Long, now: Long): Long {
        val since = firstFailure ?: return normal
        if (tried) return normal
        return minOf(normal, (since + APN_OUTAGE_MS - now).coerceAtLeast(500L))
    }
}
