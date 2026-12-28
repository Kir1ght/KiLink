package com.csqtt.client.direct

import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.VpnService
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.QuickToggleTileService
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunVpnService
import com.csqtt.client.ui.v2.design.*
import com.csqtt.client.ui.v2.screens.connection.V2ConnectionScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = com.csqtt.client.CsqttApplication::class)
class DirectUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun option(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun render() {
        compose.setContent {
            val store = remember { SettingsStore(context) }
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) { V2ConnectionScreen(store,"V 2.0.0-r4",{}, {}) }
        }
    }

    @Test fun threeModesAndIndependentSubscriptionPanel() {
        render()
        option(R.string.dx_vk).assertIsSelected()
        option(R.string.dx_direct).performClick()
        option(R.string.dx_direct).assertIsSelected()
        compose.onNodeWithText("Параметры подключения").performScrollTo().performClick()
        option(R.string.dx_add).performScrollTo().performClick()
        option(R.string.dx_paste).assertHasClickAction()
        option(R.string.dx_files).assertHasClickAction()
        option(R.string.root_cancel).performClick()
        option(R.string.dx_auto).performClick()
        option(R.string.dx_auto).assertIsSelected()
        compose.onNodeWithText("Параметры подключения").performScrollTo().performClick()
        option(R.string.dx_auto_hint).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Авто на Wi-Fi").assertDoesNotExist()
        compose.onNodeWithText("Запускать Авто в простое").assertDoesNotExist()
        option(R.string.dx_data_title).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.qs_add,context.getString(R.string.qs_auto)))
            .performScrollTo().assertHasClickAction()
        option(R.string.dx_vk).performClick()
        compose.onNodeWithText("Способ подключения и SIM").assertDoesNotExist()
        option(R.string.root_apn_heading).assertDoesNotExist()
    }

    @Test fun masterRootRequiresOptInAndDoesNotEnableLegacyFeatures() {
        val gate = com.csqtt.client.root.RootAccess
        assertFalse(gate.allowed)
        assertThrows(IllegalStateException::class.java) { gate.operation { fail() } }
        assertTrue(gate.set(context,true))
        try {
            gate.operation { assertFalse(gate.set(context,false)) }
            render()
            option(R.string.dx_auto).performClick()
            compose.onNodeWithText("Параметры подключения").performScrollTo().performClick()
            compose.onNodeWithText("Root TUN",substring = true).assertDoesNotExist()
            option(R.string.strict_xray).performScrollTo().assertHasClickAction()
        } finally { assertTrue(gate.set(context,false)) }
    }

    @Test fun compactMenuSkipsHiddenModesWithoutStartingAConnection() {
        Direct.layout(HomeLayout(compact = true,hidden = setOf(Mode.MANUAL)))
        Direct.changeMode(Mode.VK)
        try {
            render()
            option(R.string.dx_auto).assertDoesNotExist()
            option(R.string.dx_vk).performClick()
            option(R.string.dx_direct).assertDoesNotExist()
            option(R.string.dx_auto).performClick()
            compose.waitForIdle()
            assertEquals(Mode.AUTO,Direct.mode.value)
            assertFalse(Direct.active || Direct.vkActive)
            assertNull(SessionSwitch.pending.value)
            option(R.string.dx_auto_hint).performScrollTo().assertIsDisplayed()
        } finally {
            Direct.layout(HomeLayout())
            Direct.changeMode(Mode.VK)
        }
    }

    @Test fun savedWifiChoiceOverridesLegacyFlagsAndRetainsSsidList() = runBlocking {
        val store = SettingsStore(context)
        Direct.prefs.edit().putBoolean("switch_wifi",true).apply()
        try {
            assertEquals(VkWifi.AUTO,store.vkWifi.first())
            store.saveAutoPauseWifiSsids(setOf("Home"))
            for (choice in listOf(VkWifi.PAUSE,VkWifi.KEEP,VkWifi.MANUAL,VkWifi.AUTO,VkWifi.KEEP)) {
                store.saveVkWifi(choice)
                assertEquals(choice,store.vkWifi.first())
                assertEquals(choice == VkWifi.PAUSE,store.autoPauseOnWifi.first())
            }
            assertEquals(setOf("Home"),store.autoPauseWifiSsids.first())
        } finally {
            Direct.prefs.edit().remove("switch_wifi").apply()
            store.saveVkWifi(VkWifi.KEEP)
            store.saveAutoPauseWifiSsids(emptySet())
        }
    }

    @Test fun vkSwitchRejectsMissingAppsAndTransportOnlyLists() = runBlocking {
        val store = SettingsStore(context)
        val oldBlack = store.excludedApps.first()
        val oldWhite = store.whitelistApps.first()
        val oldMode = store.isWhitelist.first()
        try {
            for (list in listOf("", "missing.test.app", AppSelection.vkTransport(context).joinToString(","))) {
                store.saveAppRoutingLists("",list,true)
                assertFalse(AppSelection.canStartVk(context))
            }
            store.saveAppRoutingLists("","",false)
            assertTrue(AppSelection.canStartVk(context))
        } finally {
            store.saveAppRoutingLists(oldBlack,oldWhite,oldMode)
        }
    }

    @Test fun routingRequiresExplicitReplacementOfRemovedProfile() {
        val prefs = context.getSharedPreferences("traffic",0)
        for (raw in listOf("""{"enabled":true}""", "invalid", """{"mode":"ADVANCED","block":["domain:example.org"]}""")) {
            prefs.edit().putString("profile_1",raw).apply()
            assertTrue(TrafficProfile.needsReview(context))
            for (mode in Mode.entries) {
                SessionSwitch.request(context,mode,auto = true)
                assertNull(SessionSwitch.pending.value)
            }
            assertEquals(raw,prefs.getString("profile_1",null))
        }
        compose.setContent {
            val store = remember { SettingsStore(context) }
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) {
                com.csqtt.client.ui.v2.screens.routing.V2RoutingScreen(store, "2.4.8", {})
            }
        }
        compose.onNodeWithText("Расширенные").assertDoesNotExist()
        compose.onNodeWithText("Прежний режим удалён",substring = true).assertExists()
        compose.onNodeWithText("Простой").performClick()
        compose.onNodeWithText("Применить").performClick()
        assertEquals(TrafficProfile(RuleMode.SIMPLE),TrafficProfile.read(context))
        compose.onNodeWithText("Обычные").performScrollTo().performClick()
        compose.onNodeWithText("Применить").performClick()
        assertEquals(TrafficProfile(),TrafficProfile.read(context))
    }

    @Test fun authorAndProjectPrecedeUpstreamLicenses() {
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) {
                com.csqtt.client.ui.v2.screens.settings.V2AboutScreen("2.4.8",{})
            }
        }
        compose.onNodeWithText("Главный автор KiLink").assertIsDisplayed()
        compose.onNodeWithText("Репозиторий Kir1ght/KiLink").assertHasClickAction()
        val author = compose.onNodeWithText("Профиль @Kir1ght на GitHub").assertHasClickAction()
        val license = compose.onNodeWithText("CSQTT-LICENSE").assertHasClickAction()
        assertTrue(author.fetchSemanticsNode().boundsInRoot.top < license.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test fun emptyLibraryMainButtonOpensImportInsteadOfStartingVpn() {
        Direct.changeMode(Mode.MANUAL)
        render()
        compose.onNodeWithText("Добавить сервер").performClick()
        option(R.string.dx_files).assertHasClickAction()
        assertNull(SessionSwitch.pending.value)
    }

    @Test fun changingTransportDoesNotSilentlyDropTheConnection() {
        Direct.changeMode(Mode.MANUAL)
        Direct.backend.value = Mode.MANUAL
        Direct.status.value = Status(Stage.ONLINE)
        try {
            render()
            option(R.string.dx_vk).performClick()
            compose.onNodeWithText("Сменить режим?").assertDoesNotExist()
            assertEquals(Mode.VK, Direct.mode.value)
            option(R.string.dx_auto).performClick()
            assertEquals(Mode.MANUAL, Direct.backend.value)
            option(R.string.dx_stop).assertDoesNotExist()
            compose.onNodeWithText("• " + context.getString(R.string.dx_direct)).performClick()
            assertEquals(Stage.ONLINE, Direct.status.value.stage)
            option(R.string.dx_stop).assertHasClickAction()
        } finally { Direct.status.value = Status() }
    }

    @Test fun blockedTunnelOffersStopWithoutASecondConfirmation() {
        Direct.changeMode(Mode.MANUAL)
        Direct.backend.value = Mode.MANUAL
        Direct.status.value = Status(Stage.BLOCKED)
        try {
            render()
            option(R.string.dx_blocked).assertIsDisplayed()
            option(R.string.dx_stop).assertHasClickAction().performClick()
            val app = context.applicationContext as android.app.Application
            assertEquals(Direct.STOP,org.robolectric.Shadows.shadowOf(app).nextStartedService.action)
        } finally { Direct.status.value = Status() }
    }

    @Test fun allQuickSettingsTilesAndAppControlledVpnAreDeclared() {
        for (c in listOf(QuickToggleTileService::class.java, DirectTile::class.java, AutoTile::class.java)) {
            val info = context.packageManager.getServiceInfo(ComponentName(context,c),0)
            assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE",info.permission)
            assertTrue(info.exported)
        }
        val vpn = context.packageManager.getServiceInfo(ComponentName(context,TunVpnService::class.java),
            PackageManager.GET_META_DATA)
        assertFalse(vpn.metaData.getBoolean(VpnService.SERVICE_META_DATA_SUPPORTS_ALWAYS_ON,true))
        assertEquals("android.permission.BIND_VPN_SERVICE",vpn.permission)
    }

    @Test fun encryptedSubscriptionsSurviveRestartAndBadUpdates() = runBlocking {
        var feed = "vless://97305c7a-89c0-4b00-8673-604f63c64f54@edge.example:443?security=tls#First"
        val sub = "https://sub.example/token-123"
        val localKey = SecretKeySpec(ByteArray(32) { (it+4).toByte() },"AES")
        fun make() = Catalog(context, { _, _ -> parseContent(feed) }, { localKey })
        val catalog = make()
        catalog.ready.await()
        catalog.add(sub,"Home").join()
        val g = catalog.groups.value.single()
        assertEquals("First",g.nodes.single().title)
        val f = File(context.noBackupFilesDir,"xray-feeds/"+g.id)
        assertTrue(f.exists())
        assertFalse(f.readText().contains("token-123"))
        assertFalse(f.readText().contains("edge.example"))
        val restarted = make()
        restarted.ready.await()
        assertEquals(g,restarted.groups.value.single())
        feed = "<html>error</html>"
        restarted.refresh(g).join()
        assertEquals(g,restarted.groups.value.single())
        feed = "trojan://demo@other.example:443#New"
        restarted.refresh(g).join()
        val changed = restarted.groups.value.single()
        assertEquals(g.id,changed.id)
        assertEquals("New",changed.nodes.single().title)
        restarted.remove(changed).join()
        assertTrue(restarted.groups.value.isEmpty())
        assertFalse(f.exists())
    }

    @Test fun strictGuardIsExplicitAndIndependentOfAppExceptions() {
        val original = TrafficProfile.read(context)
        val rules = TrafficProfile(mode = RuleMode.SIMPLE)
        rules.save(context)
        try {
            assertFalse(Direct.strict.value)
            assertTrue(Direct.setStrict(true))
            assertTrue(SessionSwitch.protected)
            assertEquals(AppSelection(),runBlocking { AppSelection.xray(context) })
            Direct.status.value = Status(Stage.BLOCKED)
            assertFalse(Direct.setStrict(false))
        } finally {
            Direct.status.value = Status()
            assertTrue(Direct.setStrict(false))
            original.save(context)
        }
    }

    @Config(qualifiers = "w393dp-h850dp-xxhdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun autoChecklistAndThresholdsSurviveReopening() {
        val nodes = listOf("First","Second").map { name ->
            DirectImport.parse("trojan://test@$name.example:443#$name").nodes.single()
        }
        runBlocking { Direct.catalog.ready.await() }
        Direct.catalog.groups.value = listOf(Group("id","Local feed","",0L,nodes,0))
        Direct.changeMode(Mode.AUTO)
        render()
        compose.onNodeWithText("Настроить автовыбор").assertDoesNotExist()
        compose.onNodeWithText("Параметры подключения").performScrollTo().performClick()
        compose.onNodeWithText("Настроить автовыбор").performScrollTo().performClick()
        compose.onNodeWithText("250").performScrollTo().performTextReplacement("320")
        compose.onNodeWithText("150").performScrollTo().performTextReplacement("170")
        compose.onNodeWithText("Только выбранные · 0").performScrollTo().performClick()
        compose.onNodeWithText("Second").performClick()
        compose.onNodeWithText("Готово").performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.waitForIdle()
        val saved = AutoPolicy.read(Direct.prefs)
        assertEquals(AutoPolicy(320,170,setOf(nodes[1].key)),saved)
        assertEquals(listOf(nodes[1]),Direct.available(Mode.AUTO))
        assertFalse(Direct.active)
        compose.onNodeWithText("Настроить автовыбор").performScrollTo().performClick()
        compose.onNodeWithText("320").assertExists()
        compose.onNodeWithText("170").assertExists()
        compose.onNodeWithText("Только выбранные · 1").performScrollTo().assertIsSelected()
    }

    @Test fun manualChoicePersistsTheSelectedEndpoint() {
        val n = DirectImport.parse("vless://97305c7a-89c0-4b00-8673-604f63c64f54@edge.example:443?security=tls#One").nodes.single()
        runBlocking { Direct.catalog.ready.await() }
        Direct.catalog.groups.value = listOf(Group("id","Local feed","",0L,listOf(n),0))
        Direct.changeMode(Mode.AUTO)
        render()
        option(R.string.dx_servers).performScrollTo().performClick()
        compose.onNodeWithText("One").performClick()
        compose.waitForIdle()
        assertEquals(n.key,Direct.selected.value)
        assertEquals(Mode.MANUAL,Direct.mode.value)
    }
}
