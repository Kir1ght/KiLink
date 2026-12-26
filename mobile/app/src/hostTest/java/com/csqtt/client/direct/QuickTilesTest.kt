package com.csqtt.client.direct

import android.content.ComponentName
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.QuickToggleTileService
import com.csqtt.client.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = com.csqtt.client.CsqttApplication::class)
class QuickTilesTest {
    @Test fun threeComponentsKeepBothUpgradeIdentities() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(QuickToggleTileService::class.java,Mode.VK.quickTile.service)
        assertEquals(DirectTile::class.java,Mode.MANUAL.quickTile.service)
        assertEquals(AutoTile::class.java,Mode.AUTO.quickTile.service)
        assertEquals(R.drawable.ic_qs_auto,Mode.AUTO.quickTile.icon)
        assertEquals(3,QuickTile.entries.map { it.icon }.distinct().size)
        assertEquals(listOf("Через ВК","Прямой","Авто"),Mode.entries.map { context.getString(it.quickTile.title) })
        for (tile in QuickTile.entries) {
            val info = context.packageManager.getServiceInfo(ComponentName(context,tile.service),0)
            assertTrue(info.exported)
            assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE",info.permission)
        }
    }

    @Test fun onlyOwnerShowsSessionAndCanStopIt() {
        val modes = listOf(Mode.MANUAL,Mode.AUTO)
        for (target in modes) for (backend in modes) {
            val online = Status(Stage.ONLINE)
            val owner = target == backend
            assertEquals(if (owner) online else Status(),target.quickTile.status(backend,online))
            assertEquals(if (owner) TileAction.STOP else TileAction.OPEN,
                xrayTileAction(target,backend,online,false))
            assertEquals(TileAction.START,xrayTileAction(target,backend,Status(),false))
            for (stage in listOf(Stage.WAIT,Stage.BLOCKED,Stage.VERIFY,Stage.STARTING,Stage.SELECTING))
                assertEquals(if (owner) TileAction.STOP else TileAction.OPEN,
                    xrayTileAction(target,backend,Status(stage),false))
            assertEquals(TileAction.OPEN,xrayTileAction(target,backend,online,true))
            assertEquals(TileAction.OPEN,xrayTileAction(target,backend,Status(),true))
        }
    }
}
