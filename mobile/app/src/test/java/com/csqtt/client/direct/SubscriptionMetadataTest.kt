package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class SubscriptionMetadataTest {
    @Test fun onlyNumericProviderFieldsSurvive() {
        val usage = feedUsage(" Upload = 21; DOWNLOAD=79; total=300; expire=1800000000; token=private")
        assertEquals(FeedUsage(100L,300L,1800000000000L),usage)
        assertFalse(usage.toString().contains("private"))
        assertEquals(FeedUsage(0L),feedUsage("download=0;total=0;expire=0"))
        assertEquals(FeedUsage(total = 12L),feedUsage("total=12; upload=-1; download=30"))
    }

    @Test fun invalidOrAmbiguousCountersDoNotWrapOrBecomeZero() {
        for (header in listOf(null,"", "upload=1;UPLOAD=2", "upload=${Long.MAX_VALUE};download=1",
            "total=12;TOTAL=12", "expire=${Long.MAX_VALUE}", "total=+1", "total=1\r\nInjected: 1",
            "expire=10;" + "x".repeat(1024))) assertEquals(FeedUsage(),feedUsage(header))
    }

    @Test fun dailyRenewalRequiresActiveOptedInRemoteFeed() {
        val group = Group("id","Demo","https://example.org/",1L,emptyList(),0)
        val next = 86_400_001L
        assertFalse(group.due(next))
        val opted = group.copy(autoRefresh = true)
        assertFalse(opted.due(next - 1))
        assertTrue(opted.due(next))
        assertFalse(opted.copy(enabled = false).due(next))
        assertFalse(opted.copy(url = "").due(next))
        assertFalse(opted.copy(lastSuccess = next).due(next))
    }
}
