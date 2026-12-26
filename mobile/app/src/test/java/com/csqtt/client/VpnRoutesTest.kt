package com.csqtt.client

import org.junit.Assert.*
import org.junit.Test

class VpnRoutesTest {
    @Test fun normalizedNetwork() {
        assertEquals(listOf("192.168.10.0/24"),ipv4Prefixes("192.168.10.5/24"))
    }

    @Test fun inclusiveIpv4RangesDoNotCaptureNeighboursOrOverflow() {
        assertEquals(listOf("192.0.2.3/32","192.0.2.4/30","192.0.2.8/31","192.0.2.10/32"),
            ipv4Prefixes("192.0.2.3-192.0.2.10"))
        assertEquals(listOf("0.0.0.0/1"), ipv4Prefixes("0.0.0.0-127.255.255.255"))
        assertEquals(listOf("255.255.255.255/32"),ipv4Prefixes("255.255.255.255-255.255.255.255"))
        for (bad in listOf("10.0.0.1-10.0.0.0","0.0.0.0-255.255.255.255","1.2.3.4-a.b.c.d"))
            assertThrows(IllegalArgumentException::class.java) { ipv4Prefixes(bad) }
    }
}
