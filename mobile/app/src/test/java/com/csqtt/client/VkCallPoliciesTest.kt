package com.csqtt.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VkCallPoliciesTest {
    @Test
    fun transientFailuresSucceedOnTheThirdAttempt() = runBlocking {
        var attempts = 0
        val result = runVkCallAttempts {
            attempts++
            if (attempts == 3) VkApiResult.Ok("hash") else VkApiResult.Failed("temporary")
        }
        assertEquals(3, attempts)
        assertEquals("hash", (result as VkApiResult.Ok).value)
    }

    @Test
    fun ordinaryFailureStopsAfterThreeAttempts() = runBlocking {
        var attempts = 0
        val result = runVkCallAttempts<String> {
            attempts++
            VkApiResult.Failed("temporary")
        }
        assertEquals(3, attempts)
        assertTrue(result is VkApiResult.Failed)
    }

    @Test
    fun accountAndFloodErrorsStopAfterOneRequest() = runBlocking {
        for (code in listOf(4, 5, 6, 9, 17, 27, 28, 29, 429)) {
            var attempts = 0
            val result = runVkCallAttempts<String> {
                attempts++
                VkApiResult.ApiError(code, "private")
            } as VkApiResult.ApiError
            assertEquals(1, attempts)
            val reason = requireNotNull(VkApi.stopReason(result))
            assertTrue("private" !in reason)
            assertEquals(code in listOf(6, 9, 29, 429), "ограничил" in reason)
        }
    }

    @Test
    fun invalidTokenIsNeverRetried() = runBlocking {
        var attempts = 0
        val result = runVkCallAttempts<String> {
            attempts++
            VkApiResult.ApiError(5, "authorization failed")
        }
        assertEquals(1, attempts)
        assertTrue(result is VkApiResult.ApiError)
    }

    @Test
    fun requestStartsRespectTheConfiguredInterval() = runBlocking {
        var now = 0L
        val starts = ArrayList<Long>()
        val pacer = VkRequestPacer(202L, { now }, { wait -> now += wait })
        repeat(18) {
            pacer.awaitRequestSlot()
            starts.add(now)
            now += if (it % 2 == 0) 20L else 350L
        }
        assertTrue(starts.zipWithNext().all { (first, second) -> second - first >= 202L })
    }
}
