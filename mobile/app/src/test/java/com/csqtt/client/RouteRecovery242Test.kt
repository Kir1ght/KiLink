package com.csqtt.client

import com.csqtt.client.direct.SwitchIntent
import com.csqtt.client.root.recoveryDelayMs
import com.csqtt.client.ui.v2.screens.deploy.*
import org.junit.Assert.*
import org.junit.Test

class RouteRecovery242Test {
    @Test fun probeCannotBeReusedAfterSwapOrExpiry() {
        val gate = RoutePermit<String>()
        assertFalse(gate.issue(null, 0))
        assertTrue(gate.issue("lte", 0))
        assertFalse(gate.consume("wifi", 5))
        assertFalse(gate.consume("lte", 6))
        gate.issue("lte", 7)
        assertFalse(gate.consume("lte", 8_008))
        gate.issue("lte", 8_009)
        assertTrue(gate.consume("lte", 8_010))
        assertFalse(gate.consume("lte", 8_010))
    }

    @Test fun repeatedNativeFailuresRequireANewSignal() {
        val gate = RoutePermit<Int>()
        repeat(3) { gate.rejected(1) }
        repeat(100) { assertFalse(gate.issue(1, it * 15_000L)) }
        gate.offline()
        assertFalse(gate.issue(1, 2_000_000))
        gate.offline()
        gate.offline()
        assertTrue(gate.issue(1, 2_020_000))
        repeat(3) { gate.rejected(1) }
        assertTrue(gate.issue(2, 2_020_010))
    }

    @Test fun noSpawnOfflineAndOneAfterReturnUnlessStopped() {
        for (manual in listOf(false, true)) {
            val lifecycle = TunnelLifecycleState()
            val epoch = lifecycle.requestStart()
            val first = lifecycle.reserveProcess(epoch, true)!!
            val pause = NetworkPauseGate()
            val gate = RoutePermit<Int>()
            var clock = 0L
            assertTrue(isRouteFailure("os error 101)"))
            assertTrue(isRouteFailure("os error 113)"))
            assertFalse(isRouteFailure("API 5: auth"))
            assertTrue(lifecycle.processEnded(first))
            assertTrue(pause.pause())
            assertFalse(pause.pause())
            clock += recoveryDelayMs(1)
            assertTrue(clock <= 5_000)
            repeat(10) {
                assertFalse(gate.consume(null, clock))
                gate.offline()
                clock += recoveryDelayMs(it + 2)
            }
            if (manual) lifecycle.requestStop()
            gate.issue(2, clock)
            var spawned = 0
            repeat(5) {
                if (pause.resume() && gate.consume(2, clock) &&
                    lifecycle.reserveProcess(epoch, true) != null) spawned++
            }
            assertEquals(if (manual) 0 else 1, spawned)
        }
    }

    @Test fun onlyLatestAutomaticStartOwnsReturn() {
        val s = SwitchIntent()
        val stale = s.next(false)
        val current = s.next(false)
        s.accepted(stale, 8)
        assertNull(s.returnProfile)
        s.accepted(current, 2)
        assertEquals(2, s.returnProfile)
        s.next(true)
        s.accepted(current, 2)
        assertNull(s.returnProfile)
    }

    @Test fun localCredentialsAreIndependentOfFreshPanelProbe() {
        val now = System.currentTimeMillis()
        val ok = ServerInspectionResult(checkedAtMs = now, isSuccess = true,
            serviceStatus = "inactive", panelChecked = true, panelAvailable = true)
        assertEquals("доступна", panelStatus(verifiedPanel(ok)))
        assertEquals("недоступна", panelStatus(verifiedPanel(ok.copy(panelAvailable = false))))
        for (r in listOf(null, ok.copy(checkedAtMs = 1), ok.copy(checkedAtMs = now + 60_000),
            ok.copy(isSuccess = false), ok.copy(panelChecked = false))) {
            assertEquals("не проверена", panelStatus(verifiedPanel(r)))
        }
        assertEquals("не сохранены", credentialsStatus("", " "))
        assertEquals("неполные", credentialsStatus("u", ""))
        assertEquals("неполные", credentialsStatus("", "p"))
        assertEquals("сохранены", credentialsStatus("u", "p"))
    }
}
