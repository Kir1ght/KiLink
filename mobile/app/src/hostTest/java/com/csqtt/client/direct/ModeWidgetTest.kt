package com.csqtt.client.direct

import android.content.ComponentName
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.MainActivity
import com.csqtt.client.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = CsqttApplication::class)
class ModeWidgetTest {
    @Test fun privateProviderOpensOnlyTheRequestedMode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = ComponentName(context, ModeWidgetProvider::class.java)
        assertFalse(context.packageManager.getReceiverInfo(provider, 0).exported)
        for (mode in Mode.entries) {
            val intent = mode.widgetIntent(context)
            assertEquals(ComponentName(context, MainActivity::class.java), intent.component)
            assertEquals(Direct.OPEN_TILE, intent.action)
            assertEquals(mode.name, intent.getStringExtra(Direct.TILE_MODE))
            assertEquals(setOf(Direct.TILE_MODE), intent.extras?.keySet())
            assertNull(intent.data)
        }
    }

    @Test fun onlyTheSessionOwnerShowsDirectStatus() {
        val vk = R.string.modes_widget_pause
        for (backend in listOf(Mode.AUTO, Mode.MANUAL)) {
            for (tile in QuickTile.entries) {
                val expected = when (tile.mode) {
                    Mode.VK -> vk
                    backend -> R.string.modes_widget_online
                    else -> R.string.modes_widget_off
                }
                assertEquals(expected, tile.widgetCaption(backend, Status(Stage.ONLINE), vk))
            }
            assertEquals(R.string.modes_widget_error,
                backend.quickTile.widgetCaption(backend, Status(Stage.FAILED), vk))
        }
    }
}
