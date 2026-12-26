package com.csqtt.client.direct

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UplinkRelayTest {
    private val output = ByteArrayOutputStream()
    private fun field(s: String) = byteArrayOf(s.length.toByte()) + s.toByteArray()
    private fun request(
        address: ByteArray = byteArrayOf(3) + field("NODE.example."),
        command: Int = 1, port: Int = 443, user: String = "kilink", password: String = "secret"
    ) = byteArrayOf(5, 2, 0, 2, 1) + field(user) + field(password) +
        byteArrayOf(5, command.toByte(), 0) + address + byteArrayOf((port shr 8).toByte(), port.toByte())

    private fun parse(bytes: ByteArray): UplinkTarget? {
        output.reset()
        return uplinkHandshake(DataInputStream(bytes.inputStream()), output, "secret", "node.example", 443)
    }

    @Test fun requiresPasswordMethodAndBothCredentials() {
        assertNull(parse(byteArrayOf(5, 1, 0)))
        assertArrayEquals(byteArrayOf(5, -1), output.toByteArray())
        for (packet in listOf(request(user = "other"), request(password = "wrong"))) {
            assertNull(parse(packet))
            assertArrayEquals(byteArrayOf(5, 2, 1, 1), output.toByteArray())
        }
    }

    @Test fun acceptsOnlyConfiguredDomainPortAndConnect() {
        assertEquals(UplinkTarget(null), parse(request()))
        assertArrayEquals(byteArrayOf(5, 2, 1, 0), output.toByteArray())
        assertNull(parse(request(byteArrayOf(3) + field("node.example.other"))))
        assertNull(parse(request(port = 80)))
        assertNull(parse(request(command = 2)))
        assertNull(parse(request(command = 3)))
        assertNull(parse(request(byteArrayOf(1, 127, 0, 0, 1))))
        assertNull(parse(request(byteArrayOf(1, 10, 0, 0, 1))))
    }

    @Test fun numericTargetMustMatchHostOrPreviouslyVerifiedAddress() {
        val v4 = byteArrayOf(8, 8, 8, 8)
        val v6 = byteArrayOf(0x26, 6, 0x47, 0) + ByteArray(11) + byteArrayOf(1)
        for ((type, bytes) in listOf(1 to v4, 4 to v6)) {
            val ip = InetAddress.getByAddress(bytes)
            assertEquals(ip, parse(request(byteArrayOf(type.toByte()) + bytes))?.ip)
            assertFalse(uplinkMatches(ip, null) { false })
            assertTrue(uplinkMatches(ip, null) { it == ip })
            assertTrue(uplinkMatches(ip, ip) { error("handover must preserve identity") })
        }
    }

    @Test fun dualAlternatesWithFallbackAndHandoverFollowsCurrent() {
        val both = listOf("wifi", "cell")
        fun routes(current: String, dual: Boolean, turn: Int, available: List<String> = both) =
            uplinkOrder(available, current, "wifi", "cell", dual, turn)
        assertEquals(both, routes("cell", true, 0))
        assertEquals(both.reversed(), routes("wifi", true, 1))
        assertEquals(both, routes("wifi", false, 1))
        assertEquals(both.reversed(), routes("cell", false, 2))
        assertEquals(listOf("cell"), routes("wifi", true, 2, listOf("cell")))
        assertTrue(routes("cell", false, 1, emptyList()).isEmpty())
    }
}
