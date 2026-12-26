package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class Preferences243Test {
    @Test fun shortNetworkGapsDoNotRestartWorkingCore() {
        val link = StableUplink<String>()
        assertTrue(link.accept(null,"LTE",0))
        assertFalse(link.accept("LTE",null,100))
        assertFalse(link.accept("LTE",null,1500))
        assertTrue(link.accept("LTE","LTE",1600))
        assertFalse(link.accept("LTE",null,2000))
        assertFalse(link.accept("LTE","wifi",2500))
        assertFalse(link.accept("LTE","wifi",3300))
        assertTrue(link.accept("LTE","wifi",3400))
        assertFalse(link.accept("wifi",null,4000))
        assertTrue(link.accept("wifi",null,5800))
    }
    @Test fun delayedIdleStartCannotReplaceAnotherSession() {
        assertTrue(switchStillAllowed(true,Mode.AUTO,null,false,false))
        assertFalse(switchStillAllowed(true,Mode.AUTO,null,true,false))
        assertFalse(switchStillAllowed(true,Mode.AUTO,null,false,true))
        assertTrue(switchStillAllowed(true,Mode.AUTO,0,true,false))
        assertTrue(switchStillAllowed(true,Mode.VK,null,false,true))
        assertTrue(switchStillAllowed(false,Mode.AUTO,null,true,false))
    }

    @Test fun wifiPoliciesAreExclusive() {
        assertEquals(VkWifi.PAUSE, vkWifiPolicy(true,true))
        assertEquals(VkWifi.AUTO, vkWifiPolicy(false,true))
        assertEquals(VkWifi.KEEP, vkWifiPolicy(false,false))
        assertTrue(pauseOnSsid(emptySet(),null))
        assertFalse(pauseOnSsid(setOf("Home"),null))
        assertFalse(pauseOnSsid(setOf("Home"),"home"))
        assertTrue(pauseOnSsid(setOf("Home"),"Home"))
        for (policy in VkWifi.entries) for (bits in 0..63) {
            fun bit(k: Int) = (bits and (1 shl k)) != 0
            val choice = wifiStart(bit(0),policy,bit(1),bit(2),bit(3),bit(4),bit(5))
            assertEquals(bit(0) && !bit(2) && !bit(3) && !bit(4), choice == WifiStart.IDLE)
            assertEquals(policy.target != null && bit(1) && bit(2) && !bit(3) && !bit(4) && !bit(5),
                choice == WifiStart.REPLACE)
        }
    }

    @Test fun orderRecoveryAndSingleVisibleMode() {
        val first = HomeLayout().move(Mode.AUTO,-2).copy(firstOnLaunch = true)
        assertEquals(Mode.AUTO,first.initial(Mode.VK))
        assertEquals(Mode.VK,first.order[1])
        val single = first.toggle(Mode.MANUAL).toggle(Mode.VK)
        assertEquals(single,single.toggle(Mode.AUTO))
        assertEquals(listOf(Mode.AUTO),single.visible)
        val recovered = HomeLayout.read("AUTO,broken,AUTO",Mode.entries.map { it.name }.toSet(),true,false)
        assertEquals(3,recovered.visible.size)
        assertEquals(Mode.MANUAL,recovered.initial(Mode.MANUAL))
    }

    @Test fun xrayAppFilterNeverWidensAnEmptyAllowList() {
        assertThrows(IllegalArgumentException::class.java) { AppSelection(true) }
    }
}
