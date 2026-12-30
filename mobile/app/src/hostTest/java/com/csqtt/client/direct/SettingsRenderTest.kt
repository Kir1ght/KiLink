package com.csqtt.client.direct

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.SettingsStore
import com.csqtt.client.ui.v2.design.*
import com.csqtt.client.ui.v2.screens.routing.V2RoutingScreen
import com.csqtt.client.ui.v2.screens.settings.V2SettingsScreen
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h850dp-xxhdpi", application = CsqttApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsRenderTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var view: View

    @Test fun liveAppearanceAndPersistence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SettingsStore(context)
        val original = runBlocking { store.appearance.first() }
        try {
            compose.setContent {
                view = LocalView.current
                val appearance = store.appearance.collectAsState(original).value
                CsqttV2Theme(appearance) {
                    Box(Modifier.fillMaxSize().background(V2Theme.colors.canvas)) {
                        V2SettingsScreen(store, "2.5.6", {}, {})
                    }
                }
            }
            fun pick(label: String, value: String) {
                compose.onNodeWithText(label).performScrollTo().performClick()
                compose.onNodeWithText(value).performClick()
                compose.waitForIdle()
            }
            compose.onNodeWithText("Внешний вид").performScrollTo().performClick()
            pick("Яркость", "Light")
            pick("Палитра", "Sage")
            pick("Поверхности", "Soft Minimal")
            compose.waitUntil(5000) { compose.onAllNodesWithText("Light · Sage · Soft Minimal").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Пример").performScrollTo()
            frame("theme-day","Пример", "Палитра", "Sage")
            pick("Яркость", "AMOLED")
            pick("Палитра", "Rose")
            pick("Поверхности", "Liquid Glass")
            compose.waitUntil(5000) { compose.onAllNodesWithText("AMOLED · Rose · Liquid Glass").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Пример").performScrollTo()
            frame("theme-oled","Пример", "Палитра", "Rose")
            val expected = Appearance(Brightness.AMOLED, Palette.ROSE, SurfaceStyle.GLASS)
            compose.waitUntil(5000) { runBlocking { SettingsStore(context).appearance.first() } == expected }
        } finally {
            runBlocking { store.saveAppearance(original) }
        }
    }

    private fun render(routing: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            view = LocalView.current
            val store = remember { SettingsStore(context) }
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) {
                Box(Modifier.fillMaxSize().background(V2Theme.colors.canvas)) {
                    if (routing) V2RoutingScreen(store, "2.5.6", {})
                    else V2SettingsScreen(store, "2.5.6", {}, {})
                }
            }
        }
    }

    // Semantics alone still find black text on a black background. Inspect the
    // actual glyphs within each unmerged label, away from the adjacent controls.
    private fun frame(name: String, vararg labels: String) {
        compose.waitForIdle()
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { view.draw(Canvas(image)) }
        System.getenv("KIRI_FACE_CAPTURES")?.let { dir ->
            File(dir).mkdirs()
            File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        for (label in labels) {
            // The home panel precedes the unrelated "Auto" dropdowns in VK settings.
            val node = if (name == "settings-home" && label == "Auto")
                compose.onAllNodesWithText(label, useUnmergedTree = true)[0]
            else compose.onNodeWithText(label, useUnmergedTree = true)
            val bounds = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            var bright = 0
            var dark = 0
            for (y in bounds.top.toInt() until bounds.bottom.toInt()) {
                for (x in bounds.left.toInt() until bounds.right.toInt()) {
                    val pixel = image.getPixel(x, y)
                    val luma = (pixel ushr 16 and 255) * .213 + (pixel ushr 8 and 255) * .715 + (pixel and 255) * .072
                    if (luma > 150) bright++
                    if (luma < 98) dark++
                }
            }
            assertTrue("$name: $label ($bright light, $dark dark)", bright > 25 && dark > 25)
        }
    }

    @Test fun panelLabelsAreReadable() {
        render(false)
        frame("settings", "Главный экран", "Автозапуск", "Wi-Fi", "Профили сетей")
        compose.onNodeWithText("Режим root").performScrollTo()
        frame("settings-more", "Режим root", "Безопасность", "Дополнительно")
        compose.onNodeWithText("Главный экран").performScrollTo()
        compose.onNodeWithText("Главный экран").performClick()
        frame("settings-home", "Один переключатель", "Начинать с первого режима", "VK Calls", "Direct", "Auto")
        compose.onNodeWithText("Wi-Fi").performScrollTo().performClick()
        compose.onNodeWithText("Перейти на Auto").performScrollTo()
        frame("settings-wifi", "Запускать Direct", "Запускать Auto", "Оставить VK", "Пауза VK", "Перейти на Direct", "Перейти на Auto")
    }

    @Test fun releaseAndBackupPanels() {
        render(false)
        compose.onNodeWithText("Резервные копии").performScrollTo().performClick()
        compose.onNodeWithText("Восстановить из файла").performScrollTo()
        compose.onNodeWithText("Создать копию").assertIsNotEnabled()
        compose.onNodeWithText("Восстановить из файла").assertIsNotEnabled()
        frame("backup","Пароль · от 12 символов")
        compose.onNodeWithText("Обновления KiLink").performScrollTo().performClick()
        compose.onNodeWithText("Проверить обновления").performScrollTo()
        frame("releases","Только Wi-Fi","Проверить обновления")
        compose.onNodeWithText("Стабильность").performScrollTo().performClick()
        compose.onNodeWithText("Восстановление зависшего соединения").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Безопасность").performScrollTo().performClick()
        compose.onNodeWithText("Проверить подключение").performScrollTo().assertIsNotEnabled()
        frame("diagnostics","Охват VPN и адрес выхода")
        compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
        compose.onNodeWithText("Dual Network").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("раздач", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test fun independentStartupSettings() {
        render(false)
        compose.onNodeWithText("Автозапуск").performScrollTo().performClick()
        compose.onNodeWithText("При открытии KiLink").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText("После перезагрузки").assertIsOff()
        compose.onNodeWithText("Direct").performScrollTo().performClick()
        compose.onNodeWithText("Только мобильная сеть").performScrollTo().performClick()
        compose.onNodeWithText("Конкретная сеть Wi-Fi").performScrollTo()
        frame("startup", "VK Calls", "Direct", "Любая сеть Wi-Fi", "Только мобильная сеть")
        assertTrue(StartupRule.read(StartupEvent.OPEN) == StartupRule(true,Mode.MANUAL,StartupNetwork.MOBILE))
    }

    @Test fun routingModesAndPinnedActions() {
        render(true)
        frame("routing", "Правила трафика", "Приложения", "IP-адреса", "Домены", "Импорт и экспорт")
        compose.onNodeWithText("Простой").performClick()
        frame("routing-simple", "Правила трафика", "Приложения", "Применить")
        compose.onNodeWithText("Домены").assertDoesNotExist()
        compose.onNodeWithText("IP-адреса").assertDoesNotExist()
        compose.onNodeWithText("Глобальный прокси").assertDoesNotExist()
        compose.onNodeWithText("Расширенные").assertDoesNotExist()
        compose.onNodeWithText("Приложения").performScrollTo()
        compose.onNodeWithText("RU напрямую").performScrollTo().performClick()
        compose.onNodeWithText("Приложения").assertHasClickAction()
        compose.onNodeWithText("Правила трафика").performScrollTo()
        frame("routing-ru","RU напрямую","Список доменов","Приложения","Применить")
        compose.onNodeWithText("Маркетплейсы напрямую").assertDoesNotExist()
        compose.onNodeWithText("Экспорт JSON").performScrollTo().assertHasClickAction()
        compose.onNodeWithText("Применить").assertIsDisplayed()
        compose.onNodeWithText("Отменить").performClick()
        compose.onNodeWithText("Домены").assertExists()
    }

    @Test fun ruHasIndependentDenyListAndWarnsAboutRealIp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = TrafficProfile.read(ctx)
        val ru = TrafficProfile(RuleMode.SIMPLE,ru = true)
        try {
            ru.save(ctx)
            render(true)
            frame("routing-active","RU напрямую","Приложения")
            compose.onNodeWithText("Приложения").performClick()
            compose.onNodeWithText("Белый список").assertDoesNotExist()
            compose.onNodeWithText("Исключённые приложения выходят в сеть с реальным IP (мимо VPN)").assertExists()
            compose.onNodeWithText("Найти и исключить",substring = true).assertExists()
            compose.onNodeWithContentDescription("Закрыть").performClick()
            compose.onNodeWithText("Список доменов").performClick()
            compose.onNodeWithText("Домены напрямую").assertExists()
            compose.onNodeWithText("Российские IP").assertDoesNotExist()
            assertTrue(TrafficProfile.read(ctx) == ru)
            compose.onNodeWithText("Применить").performClick()
            assertTrue(!TrafficProfile.read(ctx).ruActive)
        } finally { previous.save(ctx) }
    }
}
