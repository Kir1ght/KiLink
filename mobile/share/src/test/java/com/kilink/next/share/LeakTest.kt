package com.kilink.next.share

import org.junit.Assert.*
import org.junit.Test

class LeakTest {
    @Test fun publicAddresses() {
        assertEquals("1.1.1.1", numericIp("1.1.1.1", false))
        assertTrue(numericIp("2606:4700:4700::1111", true).contains(':'))
    }

    @Test fun rejectsLocalAndReservedAddresses() {
        for (ip in listOf("127.0.0.1","10.1.2.3","100.64.1.1","169.254.1.1","0.0.0.0",
            "198.18.1.1","192.0.2.1","255.255.255.255","::1","fc00::1","2001:db8::1"))
            assertThrows(Exception::class.java) { numericIp(ip, ':' in ip) }
    }

    @Test fun rejectsUnexpectedResponsesAndWrongFamily() {
        for (text in listOf("example.org","1.1.1.1:8080","1.1.1.999","1.1.1.1\n","8.8.8.8/32","2606:4700::1"))
            assertThrows(Exception::class.java) { numericIp(text, false) }
        assertThrows(Exception::class.java) { numericIp("8.8.8.8", true) }
    }
}
