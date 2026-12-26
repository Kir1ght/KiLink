package com.kilink.next.share

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class SocksTest {
    private fun ip(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(
        byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())) as Inet4Address

    @Test fun clientsMustBeUsablePeers() {
        val lan = Lan("ap0", ip(192, 168, 43, 129), 25)
        assertTrue(lan.accepts(ip(192, 168, 43, 130)))
        for (last in listOf(1, 128, 129, 255)) assertFalse(lan.accepts(ip(192, 168, 43, last)))
    }

    @Test fun rejectSpecialDestinations() {
        assertTrue(publicIp(ip(8, 8, 8, 8)))
        listOf(ip(0, 1, 2, 3), ip(10, 0, 0, 1), ip(100, 64, 0, 1), ip(127, 1, 1, 1),
            ip(169, 254, 169, 254), ip(172, 31, 1, 1), ip(192, 168, 0, 1), ip(198, 18, 0, 1),
            ip(203, 0, 113, 1), ip(224, 0, 0, 1), ip(255, 255, 255, 255),
            InetAddress.getByAddress(ByteArray(16))).forEach { assertFalse(publicIp(it)) }
    }

    @Test fun requirePasswordMethodAndBothCredentials() {
        fun checkAuth(packet: ByteArray, valid: Boolean, expected: ByteArray) {
            val output = ByteArrayOutputStream()
            assertEquals(valid, Socks(DataInputStream(packet.inputStream()), output).authenticate("test"))
            assertArrayEquals(expected, output.toByteArray())
        }
        checkAuth(byteArrayOf(5, 1, 0), false, byteArrayOf(5, -1))
        val ok = byteArrayOf(5, 2, 0, 2, 1, 6) + "kilink".toByteArray() + byteArrayOf(4) + "test".toByteArray()
        checkAuth(ok, true, byteArrayOf(5, 2, 1, 0))
        for (i in listOf(6, ok.lastIndex)) checkAuth(ok.clone().apply { this[i] = 0 }, false, byteArrayOf(5, 2, 1, 1))
    }

    @Test fun pinResolvedPublicIp() {
        val packet = byteArrayOf(5, 1, 0, 3, 9) + "test.test".toByteArray() + byteArrayOf(1, -69)
        fun request() = Socks(DataInputStream(packet.inputStream()), ByteArrayOutputStream())
        val local = ip(127, 0, 0, 1)
        val public = ip(8, 8, 8, 8)
        assertThrows(NoSuchElementException::class.java) { request().destination { arrayOf(local) } }
        val result = request().destination { arrayOf(local, public) }
        assertEquals(public, result.address)
        assertEquals(443, result.port)
    }
}
