package com.csqtt.client.direct

import android.graphics.Bitmap
import com.csqtt.client.ui.v2.design.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.csqtt.client.ui.v2.components.KiriConnectionCard
import org.junit.Assert.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.v2.navigation.CsqttV2Root
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h850dp-xxhdpi", application = com.csqtt.client.CsqttApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionFaceUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun portraitAndAccentRingAppearTogetherAndDropOnLoss() {
        val confirmed = mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        lateinit var hostView: android.view.View
        compose.setContent {
            hostView = androidx.compose.ui.platform.LocalView.current
            CsqttV2Theme(Appearance(mode = Brightness.DARK), connected = confirmed.value) {
                KiriConnectionCard("VK", "test", "", "", confirmed.value, false, true) { confirmed.value = !confirmed.value }
            }
        }
        fun capture(name: String): Pair<Double,Int> {
            // Capture the current Compose view synchronously. PixelCopy on Robolectric's surface
            // can otherwise expose the preceding buffer even after advancing the Compose clock.
            compose.waitForIdle()
            val bounds = compose.onNodeWithTag("kiri_portrait", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            val bm = Bitmap.createBitmap(bounds.width.toInt(),bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            compose.runOnIdle {
                val canvas = android.graphics.Canvas(bm)
                canvas.translate(-bounds.left, -bounds.top)
                hostView.draw(canvas)
            }
            System.getenv("KIRI_FACE_CAPTURES")?.let { dir ->
                val out = File(dir, "portrait-$name.png")
                out.parentFile?.mkdirs()
                out.outputStream().use { check(bm.compress(Bitmap.CompressFormat.PNG,100,it)) }
            }
            val top = bm.getPixel(bm.width/2,(bm.height * 0.004f).toInt().coerceAtLeast(1))
            var sum = 0L; var n = 0
            for (x in bm.width/4 until 3*bm.width/4 step 3)
                for (y in bm.height/4 until 3*bm.height/4 step 3) {
                    val p = bm.getPixel(x,y)
                    val r=p ushr 16 and 255; val g=p ushr 8 and 255; val b=p and 255
                    sum += maxOf(r,g,b)-minOf(r,g,b); n++
                }
            return Pair(sum.toDouble()/n, top and 255)
        }
        fun ticks(count: Int) {
            // Android dispatches snapshot apply/draw between real frames. Model both clocks here;
            // bulk advanceTimeBy() skips Android Looper turns while the Compose clock is paused.
            val mainLooper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            repeat(count) {
                mainLooper.idleFor(java.time.Duration.ofMillis(16))
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        }
        fun flag(value: Boolean) {
            compose.runOnIdle {
                confirmed.value = value
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            }
        }
        ticks(2)
        val idle = capture("idle")
        flag(true)
        ticks(32)
        val middle = capture("transition")
        ticks(40)
        val success = capture("connected")
        ticks(8)
        val held = capture("static")
        flag(false)
        ticks(1)
        val lost = capture("lost")
        assertTrue("neutral face: $idle",idle.first < 0.1 && idle.second < 140)
        assertTrue("halfway: $middle; final: $success",
            middle.first > 2 && middle.first < success.first * 0.8 && middle.second in idle.second+1 until success.second)
        assertTrue("connected: $success",success.first > 10 && success.second >= 195)
        assertEquals(success,held)
        assertEquals(idle,lost)
        // Manual OFF, unlike a connection failure, reverses the same artwork and border.
        flag(true)
        ticks(72)
        val connectedAgain = capture("connected-again")
        compose.onNodeWithTag("kiri_link").performClick()
        ticks(32)
        val reverse = capture("reverse")
        ticks(40)
        val disconnected = capture("disconnected")
        assertEquals(success, connectedAgain)
        assertTrue("reverse halfway: $reverse",
            reverse.first > 2 && reverse.first < success.first * 0.8 && reverse.second in idle.second+1 until success.second)
        assertEquals(idle, disconnected)
    }

    @Test fun compactMenuShowsAllModesAndMarksTheRunningOne() {
        val oldLayout = Direct.home.value
        val oldMode = Direct.mode.value
        val oldBackend = Direct.backend.value
        val oldStatus = Direct.status.value
        try {
            Direct.home.value = HomeLayout(compact = true)
            Direct.mode.value = Mode.AUTO
            Direct.backend.value = Mode.AUTO
            Direct.status.value = Status(Stage.ONLINE)
            compose.setContent {
                CsqttV2Theme(Appearance(Brightness.DARK), connected = true) { ModeBar() }
            }
            compose.onNodeWithContentDescription("Выбрать режим").performClick()
            compose.onNodeWithText("Активен").assertIsSelected().assertIsDisplayed()
            compose.onNodeWithText("VK Calls").assertIsNotSelected()
            compose.onNodeWithText("Direct").assertIsNotSelected()
            System.getenv("KIRI_FACE_CAPTURES")?.let { folder ->
                val file = File(folder, "mode-menu.png")
                file.parentFile?.mkdirs()
                val image = compose.onNode(isPopup()).captureToImage().asAndroidBitmap()
                file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
        } finally {
            compose.runOnIdle {
                Direct.home.value = oldLayout
                Direct.mode.value = oldMode
                Direct.backend.value = oldBackend
                Direct.status.value = oldStatus
            }
        }
    }

    @Test fun connectionScreenWaitsForTheServiceAndShowsOnlyOneAction() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val oldMode = Direct.mode.value
        val oldStatus = Direct.status.value
        val oldBackend = Direct.backend.value
        Direct.mode.value = Mode.VK
        compose.setContent {
            val store = remember { SettingsStore(ctx) }
            CsqttV2Root(store)
        }
        val link = compose.onNodeWithTag("kiri_link")
        fun status(s: String) {
            link.assertIsDisplayed().assertHasClickAction().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,s)
            )
        }
        fun capture(name: String) {
            val folder = System.getenv("KIRI_FACE_CAPTURES") ?: return
            val file = File(folder, "$name.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { out ->
                check(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG,100,out))
            }
        }
        try {
            compose.waitForIdle()
            status("Отключено")
            capture("vk-idle")
            compose.runOnIdle { TunnelManager.running.value = true; TunnelManager.vpnReady.value = true }
            status("Подключение...")
            compose.runOnIdle { TunnelManager.activeWorkers.value = 30 }
            status("TUN готов")
            compose.runOnIdle { TunnelManager.trafficConfirmed.value = true }
            status("Подключено")
            compose.mainClock.advanceTimeBy(1100L)
            capture("vk-online")
            compose.runOnIdle { TunnelManager.trafficConfirmed.value = false }
            status("TUN готов")
            compose.runOnIdle { TunnelManager.vpnReady.value = false }
            status("Подключение...")
            compose.runOnIdle {
                TunnelManager.running.value = false
                TunnelManager.activeWorkers.value = 0
                Direct.mode.value = Mode.AUTO
                Direct.backend.value = Mode.AUTO
                Direct.status.value = Status(Stage.VERIFY)
            }
            status(ctx.getString(R.string.dx_verify))
            val demo = DirectImport.parse("vless://00000000-0000-4000-8000-000000000001@one.example:443?security=tls#Helsinki").nodes.single()
            compose.runOnIdle { Direct.status.value = Status(Stage.ONLINE,demo,72) }
            status(ctx.getString(R.string.dx_online))
            compose.mainClock.advanceTimeBy(1100L)
            capture("auto-online")
            compose.runOnIdle { Direct.status.value = Status(Stage.BLOCKED) }
            status(ctx.getString(R.string.dx_blocked))
            capture("auto-blocked")
        } finally {
            compose.runOnIdle {
                TunnelManager.running.value = false
                TunnelManager.activeWorkers.value = 0
                TunnelManager.vpnReady.value = false
                TunnelManager.trafficConfirmed.value = false
                Direct.status.value = oldStatus
                Direct.mode.value = oldMode
                Direct.backend.value = oldBackend
            }
        }
    }
}
