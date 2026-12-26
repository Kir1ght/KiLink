package com.csqtt.client.root

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApnRecoveryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val original = ApnRow(DataSim(3, 0), 24, "25011", "internet.yota", 0, 0, "default,supl")
    private var current = ApnState(original, null)
    private var now = 0L
    private var onTick: () -> Unit = {}
    private val writes = mutableListOf<Int>()
    private val fake = object : ApnAccess {
        override suspend fun inspect(context: Context) = current
        override suspend fun apply(
            context: Context, expected: ApnState, auth: Int?, permit: () -> Boolean
        ): ApnState {
            check(expected == current && permit())
            val before = current.original ?: current.row.auth
            val next = auth ?: before
            writes.add(next)
            current = ApnState(current.row.copy(auth = next), before.takeUnless { it == next })
            return current
        }
    }

    private fun session() = ApnRecovery(fake, { now }, { now += 1_000L; onTick() })

    private suspend fun ApnRecovery.runTrial(online: () -> Boolean) {
        tryAlternative(context, 3, { true }, { true }, online)
    }

    @Test fun noRootWriteBeforeOptIn() = runBlocking {
        val recovery = session()
        recovery.runTrial { true }
        assertTrue(writes.isEmpty())
    }

    @Test fun healthyWorkersKeepTheNewAuthAndTheOriginalBackup() = runBlocking {
        val recovery = session()
        recovery.select(context, current)
        recovery.runTrial { now >= 10_000 }
        assertEquals(13_000L, now)
        assertEquals(listOf(1), writes)
        assertEquals(0, current.original)
        assertFalse(recovery.needsRestore.value)
        val restarted = session()
        restarted.initialize(context)?.join()
        assertEquals(original.recoveryKey, restarted.selected.value)
        assertFalse(restarted.available(context))
        restarted.manualEdit(context, current, null)
        assertEquals(0, current.row.auth)
        assertNull(restarted.selected.value)
    }

    @Test fun failedTrialRollsBackAtOneMinute() = runBlocking {
        val recovery = session()
        recovery.select(context, current)
        recovery.runTrial { now in 15_000L..16_000L }
        assertEquals(APN_TRIAL_MS, now)
        assertEquals(listOf(1, 0), writes)
        assertEquals(original, current.row)
        assertEquals(R.string.auto_apn_reverted, recovery.status.value)
        assertFalse(recovery.busy.value)
        assertFalse(recovery.needsRestore.value)
    }

    @Test fun disablingDuringTrialUndoesPapToNone() = runBlocking {
        current = ApnState(original.copy(auth = 1), -1)
        val recovery = session()
        recovery.select(context, current)
        onTick = { recovery.select(context, null) }
        recovery.runTrial { false }
        assertEquals(listOf(0, 1), writes)
        assertEquals(-1, current.original)
        assertNull(recovery.selected.value)
    }

    @Test fun cancellationStillRollsBack() = runBlocking {
        val recovery = session()
        recovery.select(context, current)
        onTick = { throw CancellationException() }
        try {
            recovery.runTrial { false }
            fail("Expected interruption")
        } catch (_: CancellationException) {}
        assertEquals(listOf(1, 0), writes)
        assertFalse(recovery.needsRestore.value)
    }

    @Test fun doNotOverwriteExternalChangeDuringTrial() = runBlocking {
        val recovery = session()
        recovery.select(context, current)
        onTick = { current = current.copy(row = original.copy(auth = 3)) }
        recovery.runTrial { false }
        assertEquals(listOf(1), writes)
        assertEquals(3, current.row.auth)
        assertFalse(recovery.needsRestore.value)
    }

    @Test fun interruptedJournalIsRestoredOnlyOnTheRightSim() = runBlocking {
        val recovery = session()
        recovery.select(context, current)
        onTick = { current = current.copy(row = current.row.copy(sim = DataSim(99, 1))) }
        recovery.runTrial { false }
        assertTrue(recovery.needsRestore.value)
        assertEquals(listOf(1), writes)
        current = current.copy(row = original.copy(auth = 1))
        val restarted = session()
        restarted.initialize(context)?.join()
        assertEquals(listOf(1, 0), writes)
        assertFalse(restarted.needsRestore.value)
    }

    @Test fun oldProfileAndRootConsentSurvivePreferencesAndRollback() = runBlocking {
        val before = SettingsStore(context)
        before.saveProfileName(0, "Saved profile")
        before.saveProfileConnectionSettings(0, "example.invalid", 8443, "unit-test-value", 50)
        val saved = before.readProfileConnectionSettings(0)
        assertEquals("unit-test-value", saved.connectionPassword)
        assertTrue(RootAccess.set(context,true))
        assertTrue(RootAccess.allowed)
        val oldBackup = context.getSharedPreferences("apn_original", Context.MODE_PRIVATE)
        oldBackup.edit().putInt(original.backupKey, -1).commit()
        val recovery = session()
        recovery.initialize(context)?.join()
        recovery.select(context, current)
        recovery.runTrial { false }
        val after = SettingsStore(context)
        assertEquals("Saved profile", after.profileNames.first()[0])
        assertEquals(saved, after.readProfileConnectionSettings(0))
        assertTrue(RootAccess.allowed)
        assertEquals(-1, oldBackup.getInt(original.backupKey, 99))
    }
}
