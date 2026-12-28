package com.csqtt.client.direct

import com.csqtt.client.ui.v2.design.Appearance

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
    @Test fun portableProfilesSkipDeviceSecretsAndRoundTrip() = kotlinx.coroutines.runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val store = com.csqtt.client.SettingsStore(ctx)
        store.saveProfileName(3,"Office")
        store.saveActiveProfile(3)
        store.saveConnectionPassword("demo value",3)
        store.saveProfileParticipantLink(3,com.csqtt.client.ui.legacy.utils.formatCsqttLink(
            "vpn.example",9000,"fixture",token = "must-stay-on-device"))
        store.saveAppearance(Appearance.read("amoled", "mint", "soft"))
        val profiles = store.exportConnections()
        val link = profiles.getJSONObject("3").getString("csqtt_link")
        val parsed = requireNotNull(com.csqtt.client.ui.legacy.utils.parseCsqttLink(link))
        assertEquals("",parsed.vkAccessToken)
        assertEquals("vpn.example",parsed.host)
        assertEquals("Office",profiles.getJSONObject("3").getString("profile_name"))
        assertFalse(profiles.toString().contains("vk_access_token"))
        store.saveProfileName(3,"Renamed")
        store.saveActiveProfile(0)
        store.saveAppearance(Appearance())
        store.restoreConnections(profiles)
        val result = store.exportConnections()
        val look = result.getJSONObject("appearance")
        assertEquals("AMOLED", look.getString("mode"))
        assertEquals("MINT", look.getString("palette"))
        assertEquals("SOFT", look.getString("style"))
        profiles.remove("appearance")
        store.restoreConnections(profiles)
        assertEquals("SOFT", store.exportConnections().getJSONObject("appearance").getString("style"))
        store.saveAppearance(Appearance())
        assertEquals(3,result.getInt("active"))
        assertEquals("Office",result.getJSONObject("3").getString("profile_name"))
        assertEquals("demo value",result.getJSONObject("3").getString("connection_password_local"))
        val options = portableOptions(mapOf("active" to true,"root" to true,"strict_xray" to true,
            "release_info" to "refresh","startup_BOOT" to true,"auto_included" to setOf("demo")))
        assertEquals(3,options.length())
        assertTrue(options.getBoolean("strict_xray"))
        assertFalse(options.has("active"))
    }

    @Test fun updateRequiresOfficialUrlAndDigest() {
        val name = "KiLink-2.5.2-252-arm64-RELEASE.apk"
        val item = org.json.JSONObject().put("name",name).put("size",40_000_000)
            .put("digest","sha256:" + "f".repeat(64))
            .put("browser_download_url","https://github.com/Kir1ght/KiLink/releases/download/v2.5.2/$name")
        val data = org.json.JSONObject().put("tag_name","v2.5.2").put("draft",false)
            .put("prerelease",false).put("assets",org.json.JSONArray().put(item))
        assertEquals(252,releaseFrom(data).code)
        val url = item.getString("browser_download_url")
        data.put("tag_name","arch-2.5.2-1")
        assertThrows(IllegalArgumentException::class.java) { releaseFrom(data) }
        data.put("tag_name","v2.5.2")
        item.put("browser_download_url","https://example.org/$name")
        assertThrows(IllegalArgumentException::class.java) { releaseFrom(data) }
        item.put("browser_download_url",url).put("digest","invalid")
        assertThrows(IllegalArgumentException::class.java) { releaseFrom(data) }
    }
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test fun obsoleteSharingConsentIsRemovedWithoutStoppingTheTunnel() {
        val prefs = Direct.prefs
        prefs.edit().putBoolean("active", true).putBoolean("share_enabled", true).apply()
        try {
            clearLegacyTunnelState(app)
            assertFalse(prefs.contains("share_enabled"))
            assertTrue(prefs.getBoolean("active", false))
        } finally {
            prefs.edit().remove("active").apply()
        }
    }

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
