package com.csqtt.client.root

import org.junit.Assert.*
import org.junit.Test

class MobileRecoveryPolicyTest {
    private val policy = MobileRecoveryPolicy()
    private val row = ApnRow(DataSim(3, 0), 24, "25011", "internet.yota", 0, 0, "default,supl")

    @Test fun neverChangeAnUnprovenConnection() {
        repeat(30) { assertFalse(policy.failed(it * 15_000L, 3, true)) }
        policy.connected(null)
        repeat(30) { assertFalse(policy.failed(it * 15_000L, 3, true)) }
    }

    @Test fun requireThreeFailuresAndFifteenSeconds() {
        policy.connected(3)
        assertFalse(policy.failed(0, 3, true))
        assertEquals(1_000L, policy.nextDelay(15_000L,14_000L))
        assertFalse(policy.failed(14_998, 3, true))
        assertFalse(policy.failed(14_999, 3, true))
        assertTrue(policy.failed(15_000, 3, true))
        policy.connected(3)
        assertFalse(policy.failed(50_000, 3, true))
        assertFalse(policy.failed(99_000, 3, true))
        assertTrue(policy.failed(101_000, 3, true))
    }

    @Test fun recoveryAndAirplaneModeClearPriorEvidence() {
        policy.connected(3)
        assertFalse(policy.failed(0, 3, true))
        assertFalse(policy.failed(17_000, 3, true))
        assertFalse(policy.failed(35_000, 3, false))
        assertFalse(policy.failed(55_000, 3, true))
        assertFalse(policy.failed(63_000, 3, true))
        assertFalse(policy.failed(69_999, 3, true))
        policy.resetEvidence()
        assertFalse(policy.failed(99_000, 3, true))
    }

    @Test fun writesOnlyDuringLiveMobileVk() {
        for (mask in 0..255) {
            fun flag(index: Int) = mask and (1 shl index) != 0
            assertEquals(mask == 0b10100001, apnSessionAllowed(
                flag(0),flag(1),flag(2),flag(3),flag(4),flag(5),flag(6),flag(7)))
        }
    }

    @Test fun doNotCarryAnOutageAcrossDataSims() {
        policy.connected(3)
        repeat(10) { assertFalse(policy.failed(it * 15_000L, 4, true)) }
        assertFalse(policy.failed(150_000, 3, true))
        assertFalse(policy.failed(165_000, 3, true))
        assertTrue(policy.failed(180_000, 3, true))
    }

    @Test fun oneAttemptPerOutageAndCooldownAcrossRestart() {
        policy.connected(3)
        assertEquals(1, (0..100).count { policy.failed(it * 15_000L, 3, true) })
        assertTrue(canTryApn(4_000_000L, 0))
        assertFalse(canTryApn(4_299_999L, 4_000_000L))
        assertFalse(canTryApn(3_900_000L, 4_000_000L))
        assertTrue(canTryApn(4_300_000L, 4_000_000L))
    }

    @Test fun onlyToggleExplicitNoneAndPap() {
        assertEquals(1, alternateAuth(0))
        assertEquals(0, alternateAuth(1))
        for (invalid in listOf(-1, 2, 3, 4)) assertNull(alternateAuth(invalid))
    }

    @Test fun undoOnlyTheExactTrialAndRespectExternalChanges() {
        val key = row.recoveryKey
        val trial = row.copy(auth = 1)
        assertTrue(canUndoTrial(trial, key, 0))
        assertTrue(canUndoTrial(row, key, 1))
        assertFalse(canUndoTrial(row, key, 0))
        for (changed in listOf(trial.copy(auth = 2), trial.copy(id = 33), trial.copy(apn = "other"),
            trial.copy(network = "25001"), trial.copy(sim = DataSim(8, 1)),
            trial.copy(types = "default"), trial.copy(edited = 1))) {
            assertFalse(canUndoTrial(changed, key, 0))
        }
    }

    @Test fun capProbeDelay() {
        assertEquals(listOf(2000L, 4000L, 8000L, 15000L, 15000L), (1..5).map(::recoveryDelayMs))
        assertEquals(15000L, recoveryDelayMs(1000))
    }
}
