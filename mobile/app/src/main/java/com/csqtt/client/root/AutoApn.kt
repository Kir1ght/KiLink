package com.csqtt.client.root

import android.content.Context
import android.os.SystemClock
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal object AutoApn : ApnRecovery(AndroidApn)

internal open class ApnRecovery(
    private val apn: ApnAccess,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val tick: suspend () -> Unit = { delay(1_000L) },
) {
    private companion object {
        const val TARGET = "selected"
        const val PENDING = "pending"
        const val BEFORE = "before"
        const val ATTEMPT = "attempt"
    }
    private val transaction = Mutex()
    private val target = MutableStateFlow<String?>(null)
    private val message = MutableStateFlow(0)
    private val row = MutableStateFlow<ApnState?>(null)
    private val inProgress = MutableStateFlow(false)
    private val pending = MutableStateFlow(false)
    val selected = target.asStateFlow()
    val status = message.asStateFlow()
    val latest = row.asStateFlow()
    val busy = inProgress.asStateFlow()
    val needsRestore = pending.asStateFlow()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("auto_apn_v2", Context.MODE_PRIVATE)

    fun initialize(ctx: Context): kotlinx.coroutines.Job? {
        val allowed = apn !== AndroidApn || RootAccess.allowed
        target.value = prefs(ctx).getString(TARGET, null).takeIf { allowed }
        pending.value = prefs(ctx).contains(PENDING)
        return if (allowed && pending.value && (apn !== AndroidApn || AndroidApn.writable(ctx)))
            TunnelManager.scope.launch { retryRestore(ctx) } else null
    }

    private fun report(ctx: Context, id: Int) {
        message.value = id
        TunnelManager.updateLog("auto_apn_$id", "[APN] " + ctx.getString(id), 20, false)
    }

    fun select(ctx: Context, current: ApnState?) {
        if (current != null) {
            if (apn === AndroidApn && !RootAccess.allowed) return
            if (inProgress.value || pending.value || alternateAuth(current.row.auth) == null) return
            row.value = current
        }
        val key = current?.row?.recoveryKey
        target.value = key
        prefs(ctx).edit().putString(TARGET, key).apply()
        if (!inProgress.value && !pending.value) message.value = 0
    }

    suspend fun manualEdit(ctx: Context, expected: ApnState, auth: Int?): ApnState {
        if (!transaction.tryLock()) throw ApnFailure(ApnIssue.CHANGED)
        try {
            if (pending.value) throw ApnFailure(ApnIssue.CHANGED)
            val actual = apn.apply(ctx, expected, auth)
            select(ctx, null)
            row.value = actual
            return actual
        } finally {
            transaction.unlock()
        }
    }

    fun available(ctx: Context) = (apn !== AndroidApn || RootAccess.allowed) &&
        target.value != null && !pending.value && !inProgress.value &&
        canTryApn(System.currentTimeMillis(), prefs(ctx).getLong(ATTEMPT, 0))

    private fun clearJournal(ctx: Context) {
        if (!prefs(ctx).edit().remove(PENDING).remove(BEFORE).commit()) throw ApnFailure(ApnIssue.STORAGE)
        pending.value = false
    }

    private suspend fun restore(ctx: Context) {
        if (apn === AndroidApn && !AndroidApn.writable(ctx)) {
            report(ctx, R.string.auto_apn_deferred)
            return
        }
        val prefs = prefs(ctx)
        val key = prefs.getString(PENDING, null) ?: throw ApnFailure(ApnIssue.STORAGE)
        val previous = prefs.getInt(BEFORE, -2)
        val current = apn.inspect(ctx)
        row.value = current
        if (current.row.recoveryKey != key) throw ApnFailure(ApnIssue.CHANGED)
        val result = when {
            canUndoTrial(current.row, key, previous) -> {
                row.value = apn.apply(ctx, current, previous)
                R.string.auto_apn_reverted
            }
            current.row.auth == previous -> R.string.auto_apn_unchanged
            else -> R.string.auto_apn_external
        }
        clearJournal(ctx)
        report(ctx, result)
    }

    // Retain the journal across process death or a different default SIM.
    private suspend fun finish(ctx: Context) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            if (pending.value) restore(ctx)
        } catch (_: Exception) {
            report(ctx, R.string.auto_apn_restore_failed)
        } finally {
            inProgress.value = false
            transaction.unlock()
        }
    }

    suspend fun retryRestore(ctx: Context) {
        if (!pending.value || !transaction.tryLock()) return
        inProgress.value = true
        finish(ctx)
    }

    suspend fun tryAlternative(
        ctx: Context,
        sim: Int,
        mobileSession: () -> Boolean,
        stillOffline: () -> Boolean,
        healthy: () -> Boolean,
    ) = withContext(Dispatchers.IO) {
        val key = target.value ?: return@withContext
        if (!available(ctx) || !transaction.tryLock()) return@withContext
        inProgress.value = true
        fun allowed() = isActive && target.value == key && mobileSession()
        try {
            if (pending.value || !allowed() || !stillOffline()) return@withContext
            val before = apn.inspect(ctx)
            row.value = before
            val next = alternateAuth(before.row.auth)
            if (before.row.sim.id != sim || before.row.recoveryKey != key || next == null) {
                report(ctx, R.string.auto_apn_mismatch)
                return@withContext
            }
            if (!allowed() || !stillOffline()) return@withContext
            // Commit the pre-trial state first. Keep the r1 user backup independent.
            val saved = prefs(ctx).edit().putString(PENDING, key).putInt(BEFORE, before.row.auth)
                .putLong(ATTEMPT, System.currentTimeMillis()).commit()
            if (!saved) throw ApnFailure(ApnIssue.STORAGE)
            pending.value = true
            row.value = apn.apply(ctx, before, next) { allowed() && stillOffline() }
            report(ctx, if (next == 1) R.string.auto_apn_try_pap else R.string.auto_apn_try_none)
            val deadline = elapsed() + APN_TRIAL_MS
            var healthySince: Long? = null
            while (allowed() && elapsed() < deadline) {
                val now = elapsed()
                if (healthy()) {
                    val since = healthySince ?: now.also { healthySince = it }
                    if (now - since >= 3_000L) {
                        val verified = apn.inspect(ctx)
                        if (verified != row.value || !allowed() || !healthy()) return@withContext
                        clearJournal(ctx)
                        report(ctx, R.string.auto_apn_success)
                        return@withContext
                    }
                } else healthySince = null
                tick()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            report(ctx, R.string.auto_apn_failed)
        } finally {
            finish(ctx)
        }
    }
}
