package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class StabilityTest {
    @Test fun cooldownIsLocalAndResetsAfterSuccess() {
        val history = ServerHistory()
        var now = 100L
        for (minutes in listOf(5,30,120,120)) {
            history.failure(1,"a",now,true)
            now += minutes * 60_000L
            assertFalse(history.allowed(1,"a",now-1))
            assertTrue(history.allowed(2,"a",now-1))
            assertTrue(history.allowed(1,"b",now-1))
            assertTrue(history.allowed(1,"a",now))
        }
        history.success(1,"a",150)
        history.failure(1,"a",now,true)
        assertTrue(history.allowed(1,"a",now+300_000))
        history.clear()
        assertTrue(history.allowed(1,"a",now))
    }

    @Test fun scoreDecaysIndependentlyOfExclusion() {
        val history = ServerHistory()
        history.success(1,"a",120)
        history.failure(1,"a",100,false)
        assertTrue(history.allowed(1,"a",101))
        assertEquals(370,history.cost(1,"a",120))
        assertEquals(120,history.cost(2,"a",120))
        history.success(1,"a",120)
        assertEquals(245,history.cost(1,"a",120))
    }

    @Test fun transferThresholdIgnoresUnsupportedAndResetCounters() {
        val mb = 1024L * 1024
        assertTrue(largeTransfer(IoPoint(0,0),IoPoint(mb,mb)))
        assertFalse(largeTransfer(IoPoint(1,0),IoPoint(mb,mb)))
        assertFalse(largeTransfer(IoPoint(-1,0),IoPoint(0,3*mb)))
        assertFalse(largeTransfer(IoPoint(500,0),IoPoint(0,3*mb)))
        assertFalse(largeTransfer(null,IoPoint(0,3*mb)))
    }
}
