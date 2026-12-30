package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnConfigurationTest {
    @Test
    fun boundedMtuForBothTransports() {
        assertEquals(1280, CsqttConstants.Vpn.DEFAULT_MTU)
        assertEquals(1360, CsqttConstants.Vpn.MAX_MTU)
    }
}
