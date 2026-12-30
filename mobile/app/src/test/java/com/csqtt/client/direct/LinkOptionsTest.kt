package com.csqtt.client.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkOptionsTest {
    @Test fun presetsAndCustomAddresses() {
        LinkOptions.presets.values.forEach {
            assertEquals(it.split(", "), LinkOptions.addresses(it))
        }
        assertEquals(listOf("10.0.0.1"), LinkOptions.addresses(" 10.0.0.1,10.0.0.1 "))
        assertEquals(listOf("9.9.9.9"), LinkOptions.addresses("9.9.9.9"))
    }

    @Test fun invalidListIsRejectedAsAWhole() {
        listOf("", "::1", "dns.example", "https://dns.example", "1.2.3", "0.0.0.0", "127.0.0.1",
            "224.0.0.1", "255.255.255.255", "1.2.3.256", "01.2.3.4", "1.2.+3.4", "1.2.3.٤",
            "1.1.1.1,", "1.1.1.1,invalid", "1.1.1.1,8.8.8.8,9.9.9.9").forEach {
            assertNull(it, LinkOptions.addresses(it))
        }
    }

    @Test fun retrySurvivesBriefConnectionsAndHeartbeatCannotSpin() {
        val retries = RetryWindow()
        assertEquals(listOf(3000L,6000L,12000L,24000L,48000L,60000L,60000L),
            List(7) { retries.failure(if (it % 2 == 0) 0 else 89_999) })
        assertEquals(3000L,retries.failure(90_000))
        val gate = HeartbeatGate()
        assertEquals(4,(0L until 60_000L).count { gate.allow(it) })
    }

    @Test fun defaultsAndManualBounds() {
        assertNull(LinkOptions.manual("1361"))
        assertEquals(1360, LinkOptions.resolveMtu("1360",1500, null))
        for (setting in listOf("", "unknown", "1279", "1501", "+1300", "1300 ")) {
            assertEquals(1280, LinkOptions.resolveMtu(setting, 1380, 1300))
        }
        assertEquals(1280, LinkOptions.resolveMtu("1280", 1500, null))
        assertEquals(1280, LinkOptions.resolveMtu("1500", 1380, null))
        assertEquals(1280, LinkOptions.resolveMtu("1280", 1200, null))
    }

    @Test fun adaptiveReservesOverheadAndRespectsBothBounds() {
        fun adaptive(link: Int?, default: Int = 1500) = LinkOptions.resolveMtu(LinkOptions.ADAPTIVE, default, link)
        assertEquals(1280, adaptive(null))
        assertEquals(1280, adaptive(0))
        assertEquals(1360, adaptive(1500))
        assertEquals(1280, adaptive(1300))
        assertEquals(1360, adaptive(9000, 1380))
        assertEquals(1280, adaptive(1500, 1200))
    }
}
