package com.csqtt.client.direct

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class ExitIpTest {
    @Test fun authenticatesBeforeSendingDomainAndHttpsPort() {
        val output = ByteArrayOutputStream()
        val reply = byteArrayOf(5, 2, 1, 0, 5, 0, 0, 1) + ByteArray(6)
        exitSocks(ProbeLogin(1234, "test"), reply.inputStream(), output)
        assertArrayEquals(byteArrayOf(5, 1, 2, 1, 5) + "probe".toByteArray() + byteArrayOf(4) +
            "test".toByteArray() + byteArrayOf(5, 1, 0, 3, 13) + "api.ipify.org".toByteArray() +
            byteArrayOf(1, 0xbb.toByte()), output.toByteArray())
    }

    @Test fun refusesNoAuthAndFailedLoginBeforeSendingTarget() {
        for (reply in listOf(byteArrayOf(5, 0), byteArrayOf(5, 2, 1, 1))) {
            val output = ByteArrayOutputStream()
            assertThrows(IllegalStateException::class.java) {
                exitSocks(ProbeLogin(1234, "test"), reply.inputStream(), output)
            }
            assertFalse(output.toString().contains("api.ipify.org"))
            if (reply.size == 2) assertEquals(3, output.size())
        }
    }

    private fun parse(response: String) = readExitIp(response.byteInputStream())

    @Test fun readsOnlyBoundedPlainIpv4() {
        assertEquals("8.8.8.8", parse("HTTP/1.0 200 OK\r\n\r\n8.8.8.8\n"))
        assertEquals("1.1.1.1", parse("HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\n1.1.1.1"))
        for (response in listOf(
            "HTTP/1.1 302 Found\r\nLocation: /\r\n\r\n8.8.8.8",
            "HTTP/1.1 200 OK\r\nContent-Length: 15\r\n\r\n8.8.8.8",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n8.8.8.8",
            "x".repeat(9000)
        )) assertThrows(Exception::class.java) { parse(response) }
        for (body in listOf("localhost", "127.0.0.1", "10.0.0.1", "008.8.8.8", "256.1.2.3",
            "8.8.8.8\nother", "8.8.8.8".repeat(100))) {
            assertThrows(Exception::class.java) { parse("HTTP/1.0 200 OK\r\n\r\n$body") }
        }
    }

    @Test fun neverFallsBackOnTunnelFailure() = runTest {
        var directCalls = 0
        val failure = runCatching {
            exitReport({ throw IOException() }, { directCalls++; "1.1.1.1" })
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(0, directCalls)
        assertEquals("Через Xray: 8.8.8.8", exitReport({ "8.8.8.8" }, null))
    }

    @Test fun comparisonIsOneShotAndPreservesCancellation() = runTest {
        var directCalls = 0
        val report = exitReport({ "8.8.8.8" }, { directCalls++; "1.1.1.1" })
        assertEquals(1, directCalls)
        assertTrue(report.contains("различаются"))
        assertTrue(exitReport({ "8.8.8.8" }, { "8.8.8.8" }).contains("совпадают"))
        val cancelled = runCatching { exitReport({ "8.8.8.8" }, { throw CancellationException() }) }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }
}
