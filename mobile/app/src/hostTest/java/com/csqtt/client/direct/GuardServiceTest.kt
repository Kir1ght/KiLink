package com.csqtt.client.direct

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.TunVpnService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = CsqttApplication::class)
class GuardServiceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test fun oldPauseDoesNotRestartAndStrictPreferenceSurvives() {
        val prefs = Direct.prefs
        val network = app.getSharedPreferences("network_backend",0)
        network.edit().putBoolean("root_tun",true).apply()
        prefs.edit().putBoolean("paused_tun",true).putBoolean("hold_after_stop",true)
            .putBoolean("active",true).putBoolean("strict_xray",true)
            .putString("per_app_node","fixture").apply()
        clearLegacyTunnelState(app)
        assertFalse(prefs.getBoolean("active",true))
        assertFalse(network.contains("root_tun"))
        for (key in listOf("paused_tun","hold_after_stop","per_app_node")) assertFalse(prefs.contains(key))
        assertTrue(prefs.getBoolean("strict_xray",false))
        assertTrue(prefs.contains("manual_stop_network"))
        prefs.edit().putBoolean("active",true).apply()
        clearLegacyTunnelState(app)
        assertTrue(prefs.getBoolean("active",false))
    }

    @Test fun startupFiltersNetworksAndRespectsManualStops() {
        for (event in StartupEvent.entries) assertFalse(StartupRule.read(event).enabled)
        for (mode in Mode.entries) {
            val rule = StartupRule(true,mode,StartupNetwork.NAMED,"Home")
            rule.save(StartupEvent.OPEN)
            assertEquals(rule,StartupRule.read(StartupEvent.OPEN))
            assertFalse(StartupRule.read(StartupEvent.BOOT).enabled)
            assertTrue(rule.matches(false,"Home",NetworkRule.DEFAULT))
            assertFalse(rule.matches(false,"home",NetworkRule.DEFAULT))
            assertFalse(rule.matches(false,null,NetworkRule.DEFAULT))
            assertFalse(rule.matches(true,"Home",NetworkRule.DEFAULT))
            assertFalse(rule.matches(false,"Home",NetworkRule.BLOCK))
            assertTrue(rule.copy(network = StartupNetwork.MOBILE).matches(true,null,NetworkRule.AUTO))
            assertFalse(rule.copy(network = StartupNetwork.WIFI).matches(true,null,NetworkRule.DEFAULT))
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        assertTrue(Startup.launcher(intent))
        assertFalse(Startup.launcher(intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertFalse(Startup.launcher(Intent(Intent.ACTION_VIEW)))
        Direct.prefs.edit().putLong("manual_stop_network",-1L).apply()
        assertTrue(ManualStop.blocked(app,45L))
        assertTrue(ManualStop.blocked(app,45L))
        assertFalse(ManualStop.blocked(app,46L))
        ManualStop.clear()
        assertFalse(ManualStop.blocked(app,45L))
    }

    @Test fun failureKeepsDescriptorAndNotificationStopReleasesIt() {
        val controller = Robolectric.buildService(TunVpnService::class.java).create()
        val service = controller.get()
        val session = DirectSession(service)
        // A pipe stands in for the service-owned descriptor. No Android VPN is started.
        val (read,write) = ParcelFileDescriptor.createPipe()
        try {
            assertTrue(Direct.setStrict(true))
            DirectSession::class.java.getDeclaredField("tun").apply { isAccessible = true }.set(session,read)
            TunVpnService::class.java.getDeclaredField("direct").apply { isAccessible = true }.set(service,session)
            Direct.prefs.edit().putBoolean("active",true).apply()
            Direct.status.value = Status(Stage.ONLINE)
            session.onCoreFailure()
            assertEquals(Stage.BLOCKED,Direct.status.value.stage)
            assertTrue(read.fileDescriptor.valid())
            assertTrue(Direct.prefs.getBoolean("active",false))
            val generation = SessionSwitch.generation
            service.directNotification("test").actions.single().actionIntent.send()
            val stop = shadowOf(app).nextStartedService
            assertEquals(Direct.STOP,stop.action)
            assertEquals(Service.START_NOT_STICKY,service.onStartCommand(stop,0,1))
            assertFalse(read.fileDescriptor.valid())
            assertFalse(Direct.prefs.getBoolean("active",true))
            assertTrue(SessionSwitch.generation > generation)
            assertTrue(Direct.prefs.contains("manual_stop_network"))
            assertTrue(Direct.strict.value)
            assertEquals(Service.START_NOT_STICKY,service.onStartCommand(stop,0,2))
            assertEquals(Service.START_NOT_STICKY,service.onStartCommand(null,0,3))
            session.onCoreFailure()
            assertEquals(Stage.OFF,Direct.status.value.stage)
        } finally {
            session.finish()
            write.close()
            read.close()
            controller.destroy()
        }
    }
}
