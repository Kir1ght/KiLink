package com.csqtt.client

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStartupProgressTest {
    @Test fun startupMilestonesAreMonotonicAcrossWorkers() {
        val progress = TunnelStartupProgress()
        for (kind in listOf("credentials", "allocated", "channel", "config_request")) {
            val event = TunnelEventParser.parse("__CSQTT_EVENT__|PROGRESS|{\"kind\":\"$kind\"}")
                as TunnelEventParser.Event.Progress
            assertTrue(progress.advance(event.kind) != null)
            assertEquals(null, progress.advance(kind))
            assertEquals(null, progress.advance("credentials"))
            assertEquals(kind, progress.stage().event)
        }
        assertEquals(null, TunnelEventParser.parse("__CSQTT_EVENT__|PROGRESS|{\"kind\":\"other\"}"))
        progress.streamReady()
        assertEquals(null, progress.advance("channel"))
        assertEquals(TunnelStartupStage.READY, progress.stage())
    }
    @Test
    fun startupStageIdentifiesTheBlockedLayer() {
        val progress = TunnelStartupProgress()
        assertEquals(TunnelStartupStage.WAITING_FOR_CREDENTIALS, progress.stage())
        assertTrue(progress.advance("credentials") != null)
        assertEquals(TunnelStartupStage.WAITING_FOR_TURN_OR_PEER, progress.stage())
        progress.streamReady()
        assertEquals(TunnelStartupStage.READY, progress.stage())
    }

    @Test
    fun concurrentCredentialEventsAnnounceOneMilestone() {
        val progress = TunnelStartupProgress()
        val announcements = AtomicInteger()
        val count = 128
        val done = CountDownLatch(count)
        val executor = Executors.newFixedThreadPool(16)
        repeat(count) {
            executor.execute {
                if (progress.advance("credentials") != null) announcements.incrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        executor.shutdownNow()
        assertEquals(1, announcements.get())
        assertEquals(TunnelStartupStage.WAITING_FOR_TURN_OR_PEER, progress.stage())
    }
}
