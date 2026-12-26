package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class NetworkProfilesTest {
    private val rules = ProfileRules(true, NetworkRule.AUTO, NetworkRule.MANUAL,
        mapOf("Home:5" to NetworkRule.BLOCK, "Office" to NetworkRule.MANUAL))

    @Test fun optOutPreservesExistingSettings() {
        val off = rules.copy(enabled = false)
        assertEquals(Mode.MANUAL, off.resolve(false, "Home:5").idleTarget(Mode.MANUAL))
        assertNull(off.resolve(false, null).idleTarget(null))
        assertNull(off.resolve(true, null).idleTarget(null))
    }

    @Test fun exactNamesOverrideWifiOnly() {
        assertEquals(NetworkRule.BLOCK, rules.resolve(false, "Home:5"))
        assertEquals(Mode.MANUAL, rules.resolve(false, "Office").idleTarget(Mode.AUTO))
        assertEquals(Mode.AUTO, rules.resolve(false, "office").idleTarget(null))
        assertEquals(Mode.MANUAL, rules.resolve(true, "Home:5").idleTarget(null))
        assertTrue(validProfileName("я".repeat(16)))
        assertFalse(validProfileName("я".repeat(17)))
    }

    @Test fun unknownNameCannotBypassExceptions() {
        for (name in listOf(null, "", "  ", "<unknown ssid>", "<UNKNOWN SSID>")) {
            assertEquals(NetworkRule.BLOCK, rules.resolve(false, name))
            assertEquals(NetworkRule.AUTO, rules.copy(named = emptyMap()).resolve(false, name))
        }
    }

    @Test fun automaticStartsRespectStopsAndExistingSessions() {
        fun start(rule: NetworkRule, policy: VkWifi = VkWifi.AUTO, vk: Boolean = false,
                  xray: Boolean = false, stopped: Boolean = false, guard: Boolean = false,
                  mobileSession: Boolean = true) = rule.start(rule.idleTarget(Mode.AUTO), policy,
            mobileSession, vk, xray, stopped, guard)
        for (rule in NetworkRule.entries) {
            assertEquals(WifiStart.NONE, start(rule, stopped = true))
            assertEquals(WifiStart.NONE, start(rule, xray = true))
            assertEquals(WifiStart.NONE, start(rule, VkWifi.PAUSE, vk = true))
            assertEquals(WifiStart.NONE, start(rule, VkWifi.KEEP, vk = true))
            assertEquals(WifiStart.NONE, start(rule, vk = true, guard = true))
            assertEquals(WifiStart.NONE, start(rule, vk = true, mobileSession = false))
        }
        assertEquals(WifiStart.NONE, start(NetworkRule.BLOCK, vk = true))
        assertEquals(WifiStart.NONE, start(NetworkRule.BLOCK))
        assertEquals(WifiStart.REPLACE, start(NetworkRule.MANUAL, vk = true))
        assertEquals(WifiStart.IDLE, start(NetworkRule.MANUAL))
    }
}
