package com.csqtt.client

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class RouteFailureTest {
    @Test fun routeErrorsAreDistinctFromAWorkerTimeout() {
        assertTrue(isRouteFailure("getCallToken: " + "x".repeat(300) + " Network is unreachable (os error 101)"))
        assertTrue(isRouteFailure("tcp connect error: ENETUNREACH"))
        assertTrue(isRouteFailure("failed (os error 101)"))
        assertFalse(isRouteFailure("DTLS handshake did not finish in time"))
        assertFalse(isRouteFailure("AUTO fallback -> WRAP-SRTP"))
        assertFalse(isRouteFailure("Connection refused (os error 111)"))
    }

    @Test fun aCrashRestartCannotRunThroughANetworkPause() = runTest {
        val gate = NetworkPauseGate()
        val lifecycle = TunnelLifecycleState()
        val epoch = lifecycle.requestStart()
        val ticket = lifecycle.reserveProcess(epoch, true)!!
        assertTrue(lifecycle.processEnded(ticket))
        assertTrue(gate.pause())
        val restart = async {
            gate.awaitOnline()
            lifecycle.reserveProcess(epoch, true)
        }
        yield()
        assertFalse(restart.isCompleted)
        assertTrue(gate.resume())
        assertNotNull(restart.await())
        assertNull(lifecycle.reserveProcess(epoch, true))
    }

    @Test fun stoppingWhileOfflinePreventsResurrection() = runTest {
        val gate = NetworkPauseGate()
        val lifecycle = TunnelLifecycleState()
        val epoch = lifecycle.requestStart()
        gate.pause()
        val restart = async {
            gate.awaitOnline()
            lifecycle.reserveProcess(epoch, true)
        }
        yield()
        lifecycle.requestStop()
        gate.reset()
        assertNull(restart.await())
    }
}
