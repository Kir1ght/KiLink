package com.csqtt.client.direct

import com.csqtt.client.LogLevel
import com.csqtt.client.TunnelLogPolicy
import org.junit.Assert.*
import org.junit.Test

class RadioSafetyTest {
    @Test fun noDisableUnlessMobileValidatedAndWifiUnused() {
        for (on in listOf(false,true)) for (mobile in listOf(false,true))
        for (wifi in listOf(false,true)) for (air in listOf(false,true))
        for (radio in listOf(false,true)) for (owned in listOf(false,true)) {
            val result = wifiAction(on,mobile,wifi,air,radio,owned)
            assertEquals(on && mobile && !wifi && !air && radio && !owned,result==WifiAction.TURN_OFF)
            if (air) assertEquals(WifiAction.KEEP,result)
            if (result==WifiAction.RESTORE) assertTrue(owned && !radio && !air)
        }
    }
    @Test fun manualWifiHasPriorityEvenWithMobileOnline() {
        assertEquals(WifiAction.RESPECT_USER,wifiAction(true,true,false,false,true,true))
    }
    @Test fun restoreOnlyWhatWeChanged() {
        assertEquals(WifiAction.RESTORE,wifiAction(true,false,false,false,false,true))
        assertEquals(WifiAction.RESTORE,wifiAction(false,true,false,false,false,true))
        assertEquals(WifiAction.KEEP,wifiAction(false,false,false,false,false,false))
    }
    @Test fun telemetryDoesNotShowBogusCounters() {
        assertNull(IoPoint(-1,-1).since(IoPoint(0,0)))
        assertNull(IoPoint(4,5).since(IoPoint(20,0)))
        assertEquals("принято 2 КиБ · передано 3 КиБ",IoPoint(3048,4072).since(IoPoint(1000,1000)))
    }
    @Test fun basicEventsAndStatsSurviveDisablingVkVerboseOutput() {
        for (key in listOf("session_xray_online","session_cell","session_power","stats","ready","vpn_stop"))
            assertTrue(TunnelLogPolicy.isAllowedWhenInactiveLogging(key,false,null))
        assertFalse(TunnelLogPolicy.isAllowedWhenInactiveLogging("worker_detail",false,LogLevel.NET))
    }
}
