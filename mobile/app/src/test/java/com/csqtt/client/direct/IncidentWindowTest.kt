package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class IncidentWindowTest {
    private val off = TunnelPhases(Stage.OFF, VkPhase.OFF)
    private val online = TunnelPhases(Stage.ONLINE, VkPhase.OFF)

    @Test fun onlyTransitionsAndRelativeSecondsAreExported() {
        val window = IncidentWindow(123456789L)
        window.add(123456789L, online)
        window.add(123457789L, online)
        window.add(123458790L, off)
        assertEquals("KiLink · состояния с начала записи\n" +
            "+0 с · Direct/Auto: подключён · VK: выключен\n" +
            "+2 с · выход из активного состояния · Direct/Auto: выключен · VK: выключен",
            window.report(123458790L))
    }

    @Test fun keepsNewestFortyIncludingVkDisconnects() {
        val window = IncidentWindow(0)
        repeat(51) { window.add(it * 1000L, if (it % 2 == 0) off else off.copy(vk = VkPhase.RUNNING)) }
        val lines = window.report(51000)!!.lines().drop(1)
        assertEquals(40, lines.size)
        assertTrue(lines.first().startsWith("+11 с"))
        assertTrue(lines.last().startsWith("+50 с · выход"))
    }

    @Test fun stopFreezesAndDoesNotExtendDeadline() {
        val window = IncidentWindow(50)
        window.add(50, online)
        window.stop()
        window.add(500, off)
        assertEquals(IncidentState(false, 1, 1), window.state(600049))
        assertNotNull(window.report(600049))
        assertNull(window.report(600050))
        assertNull(window.state(600051))
    }

    @Test fun deletionAndExpiryRejectLateEvents() {
        for (delete in listOf(true, false)) {
            val window = IncidentWindow(0)
            window.add(0, online)
            if (delete) window.clear() else window.add(600000, off)
            window.add(10, off)
            assertNull(window.report(11))
        }
    }

    @Test fun reportExplainsManualStopWithoutSystemSettings() {
        val snapshot = SecuritySnapshot(off, vkTraffic = false, rootAllowed = true, strict = false, gap = true)
        assertTrue(snapshot.report().contains("Отключить VPN"))
        assertTrue(snapshot.report().contains("разрывом разрешён: да"))
        assertTrue(snapshot.copy(strict = true).report().contains("разрывом разрешён: нет"))
        assertFalse(snapshot.report().contains("Постоянная VPN"))
    }
}
