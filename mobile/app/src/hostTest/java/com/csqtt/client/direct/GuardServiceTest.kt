package com.csqtt.client.direct

import com.csqtt.client.ui.v2.design.Appearance

import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.TunVpnService
import kotlinx.coroutines.flow.first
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
    @Test fun previousProfilesAndPartiallyFilledListsRoundTrip() {
        val old = org.json.JSONObject().put("ruDirect",true).put("ruRules",RuRouting(proxy = "private.ru").portable())
        val migrated = TrafficProfile.from(RuleMode.SIMPLE,old)
        assertTrue(migrated.ruActive)
        assertEquals("private.ru",migrated.rules.proxy)
        for (mode in RuleMode.entries) for (mask in 0..7) {
            val manual = ManualRoutes(
                if (mask and 1 != 0) "deny.example" else "",
                if (mask and 2 != 0) "private.ru" else "",
                if (mask and 4 != 0) "local.example" else ""
            )
            val profile = migrated.copy(mode = mode,manual = manual)
            val stored = profile.writeTo(org.json.JSONObject()).toString()
            assertEquals(profile,TrafficProfile.from(mode,org.json.JSONObject(stored)))
        }
    }

    @Test fun ruSkipsLocalAppListsWithoutDeletingOrReplacingServerPolicy() = kotlinx.coroutines.runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val store = com.csqtt.client.SettingsStore(ctx)
        val saved = TrafficProfile.read(ctx)
        val black = store.excludedApps.first()
        val white = store.whitelistApps.first()
        val mode = store.isWhitelist.first()
        val ru = TrafficProfile(RuleMode.SIMPLE,ru = true)
        val server = com.csqtt.client.ServerRoutingRule(true,listOf("server.example"), emptyList(),false)
        try {
            for (whitelist in listOf(false,true)) {
                ru.save(ctx)
                store.saveAppRoutingLists("black.example","white.example",whitelist)
                assertEquals(false to emptySet<String>(),AppSelection.vkPackages(ctx,ru,null))
                assertTrue(AppSelection.canStartVk(ctx))
                assertEquals(AppSelection(),AppSelection.xray(ctx))
                assertEquals(true to setOf("server.example"),AppSelection.vkPackages(ctx,ru,server))
                ru.copy(ru=false).save(ctx)
                assertEquals(whitelist to setOf(if (whitelist) "white.example" else "black.example"),
                    AppSelection.vkPackages(ctx,TrafficProfile.read(ctx),null))
                assertEquals(!whitelist,AppSelection.canStartVk(ctx))
            }
        } finally {
            store.saveAppRoutingLists(black,white,mode)
            saved.save(ctx)
        }
    }

    // Framework verifyApp calls the package manager Binder missing on the JVM.
    // Use the fixture package manager but retain Builder's actual allow/deny logic.
    @org.robolectric.annotation.Implements(android.net.VpnService.Builder::class)
    class FixturePackages {
        @org.robolectric.annotation.Implementation
        fun verifyApp(name: String) {
            InstrumentationRegistry.getInstrumentation().targetContext.packageManager.getApplicationInfo(name,0)
        }
    }

    @Config(shadows = [FixturePackages::class])
    @Test fun onlyExplicitUidExclusionsSurviveLegacyMigration() = kotlinx.coroutines.runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val packages = setOf("ru.aliexpress.buyer","com.alibaba.aliexpresshd","com.wildberries.ru","ru.ozon.app.android")
        val pm = shadowOf(ctx.packageManager)
        fun install(name: String, id: Int) {
            pm.installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply { packageName = name; uid = id }
            })
        }
        val saved = TrafficProfile.read(ctx)
        val strict = Direct.strict.value
        val shops = TrafficProfile(RuleMode.SIMPLE,ru = true,ruApps = packages)
        try {
            Direct.strict.value = false
            shops.save(ctx)
            assertEquals(shops,TrafficProfile.read(ctx))
            assertEquals(AppSelection(),AppSelection.xray(ctx))
            packages.forEachIndexed { index, name -> install(name,21000 + index) }
            install("example.other",22000)
            val custom = shops.copy(ruApps = setOf("example.other","example.missing"))
            custom.save(ctx)
            assertEquals(custom,TrafficProfile.read(ctx))
            assertEquals(setOf("example.other"), AppSelection.xray(ctx).installed)
            assertEquals(false to setOf("example.other"), AppSelection.vkPackages(ctx,custom,null))
            val controller = Robolectric.buildService(TunVpnService::class.java).create()
            try {
                // Inspect the Android 36 builder before establish; never touch a real VPN.
                val builder = controller.get().Builder()
                AppSelection.xray(ctx).filter(builder,ctx.packageName)
                val config = builder.javaClass.getDeclaredField("mConfig").apply { isAccessible = true }.get(builder)
                val excluded = config.javaClass.getField("disallowedApplications").get(config) as List<*>
                assertEquals(setOf("example.other",ctx.packageName),excluded.toSet())
                assertNull(config.javaClass.getField("allowedApplications").get(config))
            } finally { controller.destroy() }
            shops.save(ctx)
            assertEquals(AppSelection(installed = packages),AppSelection.xray(ctx))
            assertEquals(false to packages,AppSelection.vkPackages(ctx,shops,null))
            val server = com.csqtt.client.ServerRoutingRule(false,listOf("server.example"), emptyList(),false)
            assertEquals(false to setOf("server.example"),AppSelection.vkPackages(ctx,shops,server))
            Direct.strict.value = true
            assertEquals(AppSelection(),AppSelection.xray(ctx))
            assertNull(sessionRoutes(ctx,hasTun = true))
            Direct.strict.value = false
            install("example.shared",21000)
            assertEquals(packages - "ru.aliexpress.buyer",AppSelection.xray(ctx).installed)
            val old = shops.copy(ruApps = emptySet()).writeTo(org.json.JSONObject()).put("marketplaces",true)
            val migrated = TrafficProfile.from(RuleMode.SIMPLE,old)
            migrated.save(ctx)
            assertEquals(AppSelection(),AppSelection.xray(ctx))
            assertFalse(migrated.writeTo(org.json.JSONObject()).has("marketplaces"))
        } finally {
            Direct.strict.value = strict
            saved.save(ctx)
        }
    }

    @Test fun aliDomainsBelongToRuAndManualRulesWin() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val rules = RuRouting(proxy = "private.ru\n2.56.24.2\nlogin.aliexpress.com",direct = "extra.example\ngoogle.ru",block = "deny.ru")
        val shops = TrafficProfile(RuleMode.SIMPLE,ru = true,rules = rules)
        assertEquals(shops, TrafficProfile.from(RuleMode.SIMPLE,shops.writeTo(org.json.JSONObject())))
        assertEquals(rules,RuRouting.importDocument(shops.rules.portable().toString()))
        assertFalse(shops.rules.portable().has("marketplaces"))
        val vk = org.json.JSONObject(shops.json())
        assertTrue(vk.getJSONArray("direct").toString().contains("geosite:category-ru"))
        assertTrue(vk.getJSONArray("proxy").toString().contains("domain:login.aliexpress.com"))
        assertTrue(vk.getBoolean("proxy_dns"))
        val routes = requireNotNull(shops.xrayRules(ctx,false))
        val hosts = ctx.assets.open("geosite/category-ru.txt").bufferedReader().use { it.readLines().toSet() }
        assertTrue(listOf("aliexpress.ru","aliexpress.com","aliexpress-media.com","alicdn.com","aliimg.com","mmstat.com")
            .all { "domain:$it" in hosts })
        assertTrue(routes.getJSONObject(2).getJSONArray("domain").toString().contains("domain:login.aliexpress.com"))
        System.getenv("KILINK_TRAFFIC_QA")?.let {
            java.io.File(it).mkdirs()
            val node = DirectImport.parse("trojan://test@server.example:443").nodes.single()
            java.io.File(it,"shops.json").writeText(xrayConfig(node,"192.0.2.1",ProbeLogin(30001,"fixture"),routes = routes))
        }
    }

    @Test fun manualRulesStayInTheirOwnModeAndStrictKeepsBlocks() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val manual = ManualRoutes("deny.ru", "deny.ru\nprivate.ru\n2.56.24.2", "private.ru\nvk.com\n2.56.24.0/22")
        val normal = TrafficProfile(manual = manual, domains = "my.example")
        assertEquals(normal,TrafficProfile.from(RuleMode.CLASSIC,normal.writeTo(org.json.JSONObject())))
        val node = DirectImport.parse("trojan://test@server.example:443").nodes.single()
        val login = ProbeLogin(30001,"fixture")
        fun config(strict: Boolean): String {
            val previous = TrafficProfile.read(ctx)
            val wasStrict = Direct.strict.value
            try {
                normal.save(ctx)
                Direct.strict.value = strict
                assertNull(sessionRoutes(ctx,hasTun = false))
                return xrayConfig(node,"192.0.2.1",login,routes = sessionRoutes(ctx,hasTun = true))
            } finally {
                Direct.strict.value = wasStrict
                previous.save(ctx)
            }
        }
        val routes = requireNotNull(normal.xrayRules(ctx,false))
        assertEquals(listOf("block","proxy","proxy","proxy","direct","direct"),
            (0 until routes.length()).map { routes.getJSONObject(it).getString("outboundTag") })
        assertTrue(config(true).contains("blackhole"))
        assertFalse(config(true).contains("freedom"))
        assertTrue(org.json.JSONObject(normal.json()).getBoolean("overlay"))
        val simple = normal.copy(mode = RuleMode.SIMPLE)
        assertTrue(simple.json().contains("my.example"))
        assertFalse(simple.json().contains("deny.ru"))
        assertFalse(simple.copy(ru=true).json().contains("my.example"))
        assertNull(simple.xrayRules(ctx,true))
        assertThrows(IllegalArgumentException::class.java) {
            simple.copy(domains = "192.0.2.4").writeTo(org.json.JSONObject())
        }
        System.getenv("KILINK_TRAFFIC_QA")?.let {
            java.io.File(it).mkdirs()
            java.io.File(it,"manual.json").writeText(config(false))
            java.io.File(it,"manual-strict.json").writeText(config(true))
        }
    }

    @Test fun ruRoutingIsPortableAndStrictHasNoDirectPath() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val rules = RuRouting(proxy = "private.ru\n2.56.24.2",direct = "пример.рф\nextra.example\n2001:db8::/32",block = "deny.ru")
        val policy = TrafficProfile(RuleMode.SIMPLE,ru = true,rules = rules)
        val previous = TrafficProfile.read(ctx)
        try {
            policy.save(ctx)
            assertEquals(policy,TrafficProfile.read(ctx))
            assertEquals(rules,RuRouting.parse(rules.portable()))
            assertTrue(policy.json().contains("geoip:ru"))
            assertFalse(policy.json().contains("2001:db8"))
            assertEquals("block",policy.xrayRules(ctx,true)!!.getJSONObject(0).getString("outboundTag"))
            assertNull(policy.copy(mode = RuleMode.CLASSIC).xrayRules(ctx,false))
            assertEquals(AppSelection(),kotlinx.coroutines.runBlocking { AppSelection.xray(ctx) })
            val routes = requireNotNull(policy.xrayRules(ctx,false))
            assertEquals(9,routes.length())
            assertEquals("53",routes.getJSONObject(1).getString("port"))
            assertEquals(listOf("block","proxy","proxy","proxy","direct","direct","proxy","direct","direct"),
                (0 until routes.length()).map { routes.getJSONObject(it).getString("outboundTag") })
            assertTrue(routes.getJSONObject(6).getJSONArray("domain").toString().contains("geosite:google"))
            assertTrue(routes.getJSONObject(7).getJSONArray("domain").toString().contains("geosite:category-ru"))
            assertTrue(routes.getJSONObject(8).getJSONArray("ip").toString().contains("geoip:ru"))
            assertTrue(routes.toString().length < 4096)
            val force = ctx.assets.open("geosite/force-vpn-domains.txt").bufferedReader().use { it.readLines().toSet() }
            for (host in listOf("google.ru","www.google.ru","maps.google.ru","youtube.ru","instagram.ru","openai.ru","rutracker.ru"))
                assertTrue(force.any { ("." + host).endsWith("." + it.substringAfter(':')) })
            val node = DirectImport.parse("trojan://test@server.example:443").nodes.single()
            val login = ProbeLogin(30001,"fixture")
            val config = xrayConfig(node,"192.0.2.1",login,routes = routes)
            assertFalse(xrayConfig(node,"192.0.2.1",login,tun = false,routes = routes).contains("freedom"))
            System.getenv("KILINK_TRAFFIC_QA")?.let {
                java.io.File(it).mkdirs()
                java.io.File(it,"ru.json").writeText(config)
                java.io.File(it,"ru-rules.json").writeText(rules.portable().toString())
            }
        } finally { previous.save(ctx) }
    }

    @Test fun invalidRuListsAreRejected() {
        for (invalid in listOf("https://a.ru","a..ru","192.0.2.1/24","2001:db8::1/32","300.0.0.1","*.ru","a.ru\n".repeat(4096))) {
            assertThrows(IllegalArgumentException::class.java) { RuRouting(direct = invalid).checked() }
        }
        assertEquals(RuRouting(),RuRouting.parse(RuRouting().portable().put("server","unexpected")))
        val old = RuRouting().portable().apply { remove("block") }
        assertEquals("",RuRouting.importDocument(old.toString()).block)
        val duplicate = RuRouting(block=" GOOGLE.RU \n google.ru ")
        assertEquals(1,org.json.JSONObject(duplicate.vk()).getJSONArray("block").length())
        assertFalse(RuRouting(ip = false).vk().contains("geoip:ru"))
    }

    @Test fun brokenRuImportOrInactiveDraftCannotReplaceActiveRules() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = TrafficProfile.read(ctx)
        val rules = RuRouting(proxy = "private.ru",direct = "private.ru")
        val text = rules.portable().toString()
        assertEquals(rules,RuRouting.importDocument(text))
        try {
            val saved = TrafficProfile(RuleMode.CLASSIC,ru = true,rules = RuRouting(proxy = "bad url"))
            saved.save(ctx)
            assertThrows(IllegalArgumentException::class.java) { saved.copy(mode = RuleMode.SIMPLE).save(ctx) }
            for (broken in listOf(text+"!",text.dropLast(1),"{\"proxy\":\"\",${text.drop(1)}")) {
                assertThrows(Exception::class.java) { RuRouting.importDocument(broken) }
                assertEquals(saved,TrafficProfile.read(ctx))
            }
        } finally { previous.save(ctx) }
    }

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

    @Test fun supersededStopCannotKillNewSession() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val first = SessionSwitch.stopCommand(ctx)
        val current = SessionSwitch.stopCommand(ctx)
        assertFalse(SessionSwitch.acceptStop(ctx,first))
        assertTrue(SessionSwitch.acceptStop(ctx,current))
    }

    @Test fun directAndAutoGuardDnsBeforeBypassAndNeverBlockTcp443() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val policy = TrafficProfile(RuleMode.SIMPLE,ru=true,rules=RuRouting(proxy="login.aliexpress.com"))
        val node = DirectImport.parse("trojan://test@server.example:443").nodes.single()
        val login = ProbeLogin(30001,"fixture")
        val cfg = org.json.JSONObject(xrayConfig(node,"192.0.2.1",login,mtu=1500,
            routes=policy.xrayRules(ctx,false),resolvers=listOf("192.168.1.1")))
        val app = cfg.getJSONArray("inbounds").getJSONObject(0)
        assertEquals(1360,app.getJSONObject("settings").getInt("mtu"))
        assertFalse(app.getJSONObject("sniffing").getBoolean("routeOnly"))
        val rules = cfg.getJSONObject("routing").getJSONArray("rules").let { rs ->
            (0 until rs.length()).map(rs::getJSONObject)
        }
        val quic = rules.single { it.optString("port") == "443" }
        assertEquals("udp",quic.getString("network"))
        assertEquals("block",quic.getString("outboundTag"))
        val dns = rules.single { it.optString("port") == "53" }
        assertEquals("resolver",dns.getString("outboundTag"))
        assertTrue(rules.indexOf(dns) < rules.indexOfFirst { it.getString("outboundTag") == "direct" })
        assertEquals("UseIPv4",cfg.getJSONObject("dns").getString("queryStrategy"))
        assertFalse(cfg.toString().contains("192.168.1.1"))
        val resolver = cfg.getJSONArray("outbounds").getJSONObject(1).getJSONObject("settings")
        assertEquals("77.88.8.8",resolver.getString("rewriteAddress"))
        val decisions = resolver.getJSONArray("rules")
        assertEquals(28,decisions.getJSONObject(0).getInt("qType"))
        assertEquals("hijack",decisions.getJSONObject(1).getString("action"))
        assertTrue(decisions.getJSONObject(1).getJSONArray("domain").toString().contains("login.aliexpress.com"))
        assertEquals("direct",decisions.getJSONObject(decisions.length()-2).getString("action"))
        val answers = BootstrapDns.answers("""{"Status":0,"Answer":[{"type":1,"data":"127.0.0.1"},
            {"type":1,"data":"192.168.1.1"},{"type":28,"data":"::1"},{"type":1,"data":"edge.example"},
            {"type":1,"data":"8.8.8.8"}]}""")
        assertEquals(listOf("8.8.8.8"),answers.map { it.hostAddress })
    }

    @Test fun updateRequiresOfficialUrlAndDigest() {
        val name = "KiLink-2.5.6-256-arm64-RELEASE.apk"
        val item = org.json.JSONObject().put("name",name).put("size",40_000_000)
            .put("digest","sha256:" + "f".repeat(64))
            .put("browser_download_url","https://github.com/Kir1ght/KiLink/releases/download/v2.5.6/$name")
        val data = org.json.JSONObject().put("tag_name","v2.5.6").put("draft",false)
            .put("prerelease",false).put("assets",org.json.JSONArray().put(item))
        assertEquals(256,releaseFrom(data).code)
        val url = item.getString("browser_download_url")
        data.put("tag_name","arch-2.5.6-1")
        assertThrows(IllegalArgumentException::class.java) { releaseFrom(data) }
        data.put("tag_name","v2.5.6")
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

    @Test fun routingSnapshotUsesListsAndSwitchesFromTheSameRevision() = kotlinx.coroutines.runBlocking {
        val store = com.csqtt.client.SettingsStore(app)
        val oldDomains = Triple(store.directDomainsBlack.first(),store.directDomainsWhite.first(),store.domainIsWhitelist.first())
        val oldIps = Triple(store.directIpsBlack.first(),store.directIpsWhite.first(),store.ipIsWhitelist.first())
        val oldTemplate = store.templateDomainsEnabled.first()
        try {
            for (only in listOf(false,true,false)) {
                store.saveRoutingDraft(null,Triple("black.ru","white.ru",only),true,
                    Triple("192.0.2.1","192.0.2.2",only))
                val snapshot = store.routingSnapshot.first()
                assertEquals(only,snapshot.isWhitelist)
                assertEquals(only,snapshot.ipIsWhitelist)
                assertEquals(!only,snapshot.templateDomains)
                assertEquals(if (only) "white.ru" else "black.ru",snapshot.directDomains)
                assertEquals(if (only) "192.0.2.2" else "192.0.2.1",snapshot.directIps)
            }
        } finally { store.saveRoutingDraft(null,oldDomains,oldTemplate,oldIps) }
    }

    @Test fun controllerCleanupDoesNotReleaseVkAfterFailedGuardReplacement() {
        val controller = Robolectric.buildService(TunVpnService::class.java).create()
        val service = controller.get()
        val (read,write) = ParcelFileDescriptor.createPipe()
        val mutex = TunVpnService::class.java.getDeclaredField("vpnMutex").apply {
            isAccessible = true
        }.get(service) as kotlinx.coroutines.sync.Mutex
        try {
            TunVpnService::class.java.getDeclaredField("vpnInterface").apply {
                isAccessible = true
            }.set(service,read)
            assertTrue(mutex.tryLock())
            try {
                service.onStartCommand(Intent().setAction("HOLD"),0,1)
            } finally { mutex.unlock() }
            assertTrue(SessionSwitch.blocking.value)
            service.onStartCommand(Intent().setAction("STOP"),0,2)
            assertTrue(read.fileDescriptor.valid() && !service.vkReleased)
            service.onStartCommand(Intent().setAction(Direct.STOP),0,3)
            assertFalse(SessionSwitch.blocking.value)
        } finally {
            controller.destroy()
            assertFalse(read.fileDescriptor.valid())
            write.close()
        }
    }

    @Test fun manualStopAlsoReleasesTheTransitionGuard() {
        val controller = Robolectric.buildService(TunVpnService::class.java).create()
        val service = controller.get()
        val (read,write) = ParcelFileDescriptor.createPipe()
        try {
            TunVpnService::class.java.getDeclaredField("guard").apply { isAccessible = true }.set(service,read)
            SessionSwitch.blocking.value = true
            service.onStartCommand(null,0,1)
            assertTrue(service.guarding && read.fileDescriptor.valid())
            service.onStartCommand(Intent().setAction(Direct.STOP),0,2)
            assertFalse(service.guarding || SessionSwitch.blocking.value || read.fileDescriptor.valid())
        } finally {
            service.releaseGuard()
            read.close()
            write.close()
            controller.destroy()
        }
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
