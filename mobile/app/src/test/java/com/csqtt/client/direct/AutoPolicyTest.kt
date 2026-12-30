package com.csqtt.client.direct

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutoPolicyTest {
    private val policy = AutoPolicy()
    private val nodes = listOf("B","A","C").mapIndexed { i, name ->
        DirectImport.parse("vless://97305c7a-89c0-4b00-8673-604f63c64f54@edge$i.example:443?security=tls#$name").nodes.single()
    }

    @Test fun anIsolatedSpikeOrLostSampleNeverChangesServers() {
        val health = AutoHealth(policy,0)
        listOf(100,1000,100,300,null,300,120).forEachIndexed { index, ms ->
            assertEquals(HealthAction.KEEP,health.check(true,ms,index*15_000L))
        }
    }

    @Test fun bothEndsMustBeConsistentlyDifferent() {
        val health = AutoHealth(policy,0)
        assertEquals(HealthAction.KEEP,health.check(true,300,15_000))
        assertEquals(HealthAction.FIND_FASTER,health.check(true,310,30_000))
        assertTrue(health.worthwhile(300,100,118))
        assertFalse(health.worthwhile(100,100,110))
        assertFalse(health.worthwhile(300,100,200))
        assertFalse(health.worthwhile(300,160,105))
        assertFalse(health.worthwhile(300,100,null))
        assertEquals(HealthAction.KEEP,health.check(true,400,45_000))
        assertEquals(HealthAction.KEEP,health.check(true,400,60_000))
    }

    @Test fun smallDifferencesAreIgnoredEvenWithCloseThresholds() {
        val health = AutoHealth(AutoPolicy(100,99),0)
        health.check(true,105,0)
        assertEquals(HealthAction.FIND_FASTER,health.check(true,110,15_000))
        assertFalse(health.worthwhile(110,95,96))
        assertTrue(health.worthwhile(110,65,68))
        assertFalse(AutoPolicy.valid(100,100))
        assertFalse(AutoPolicy.valid(2000,110))
        assertFalse(AutoPolicy.valid(100,0))
    }

    @Test fun cooldownAppliesToLatencyButNeverToAnOutage() {
        val health = AutoHealth(policy,120_000L)
        assertEquals(HealthAction.KEEP,health.check(true,300,15_000))
        assertEquals(HealthAction.KEEP,health.check(true,300,30_000))
        assertEquals(HealthAction.KEEP,health.check(false,null,45_000))
        assertEquals(HealthAction.KEEP,health.check(true,null,60_000))
        assertEquals(HealthAction.KEEP,health.check(false,null,75_000))
        assertEquals(HealthAction.RECOVER,health.check(false,null,90_000))
    }

    @Test fun selectionsNeverWidenAfterSubscriptionChanges() {
        val onlyB = policy.copy(included = setOf(nodes[0].key))
        assertEquals(nodes,availableNodes(Mode.AUTO,nodes,"",policy))
        assertEquals(nodes.take(1),availableNodes(Mode.AUTO,nodes,"",onlyB))
        assertTrue(availableNodes(Mode.AUTO,nodes.drop(1),"",onlyB).isEmpty())
        assertTrue(availableNodes(Mode.MANUAL,nodes,"gone",policy).isEmpty())
        assertEquals(listOf(nodes[2]),availableNodes(Mode.MANUAL,nodes,nodes[2].key,onlyB))
    }

    @Test fun sortingDoesNotChangeSelectionOrSource() {
        val times = mapOf(nodes[2].address to Sample(97,"192.0.2.3"),nodes[0].address to Sample(300,"192.0.2.1"))
        assertEquals("CBA",ServerOrder.FASTEST.sort(nodes,times).joinToString("") { it.title })
        assertEquals("ABC",ServerOrder.NAME.sort(nodes,times).joinToString("") { it.title })
        assertEquals("BAC",ServerOrder.ORIGINAL.sort(nodes,times).joinToString("") { it.title })
    }

    @Test fun wifiCanChooseEitherXrayTargetWithoutInterruptingALaterStart() {
        assertEquals(Mode.MANUAL,vkWifiPolicy(false,true,true).target)
        assertEquals(Mode.AUTO,vkWifiPolicy(false,true,false).target)
        assertNull(vkWifiPolicy(true,true,true).target)
        for (target in listOf(Mode.MANUAL,Mode.AUTO)) {
            assertFalse(switchStillAllowed(true,target,null,true,false))
            assertFalse(switchStillAllowed(true,target,null,false,true))
            assertTrue(switchStillAllowed(true,target,null,false,false))
        }
    }

    @Test fun appTrafficHasNoDirectOutboundOrFallback() {
        val config = xrayConfig(nodes.first(),"192.0.2.1",ProbeLogin(30001,"fixture"))
        val json = JSONObject(config)
        assertEquals(3,json.getJSONArray("outbounds").length())
        assertFalse(config.contains("freedom"))
        assertTrue(json.getJSONObject("routing").toString().contains("853"))
        assertEquals("tun",json.getJSONArray("inbounds").getJSONObject(0).getString("protocol"))
        System.getenv("KILINK_TRAFFIC_QA")?.let {
            File(it).mkdirs()
            File(it,"strict.json").writeText(config)
        }
    }
}
