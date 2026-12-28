package com.csqtt.client.direct

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.ui.v2.design.*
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
@Config(sdk = [36],application = CsqttApplication::class)
class SubscriptionManagerTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = "https://feed.example/private-path?token=fixture"
    private val first = "trojan://test@one.example:443#First"
    private val second = "trojan://test@two.example:443#Second"
    private var raw = first
    private var usage = FeedUsage(42L,500L,1800000000000L)
    private fun makeCatalog() = Catalog(context,{ source,_ ->
        check(source == url)
        val parsed = parseContent(raw)
        FeedContent(parsed.raw,parsed.result,usage)
    },{ SecretKeySpec(ByteArray(32),"AES") })

    @Test fun historySurvivesDuplicatesErrorsAndRestart() = runBlocking {
        val catalog = makeCatalog()
        assertNull(catalog.add(url,"Home").await())
        val original = catalog.groups.value.single()
        assertFalse(original.autoRefresh)
        assertNull(catalog.configure(original,autoRefresh = true).await())
        raw = second
        usage = FeedUsage(90L,500L)
        assertNull(catalog.add(url.replace("feed.example","FEED.EXAMPLE:443") + "#title","").await())
        val newer = catalog.groups.value.single()
        assertEquals(original.updated,newer.previousAt)
        assertEquals(url,newer.url)
        assertTrue(newer.autoRefresh)
        assertNull(catalog.refresh(newer).await())
        val latest = catalog.groups.value.single()
        assertEquals(original.updated,latest.previousAt)
        raw = "<html>error</html>"
        assertNotNull(catalog.refresh(latest).await())
        assertEquals(latest,catalog.groups.value.single())
        val file = File(context.noBackupFilesDir,"xray-feeds/${latest.id}")
        val disk = file.readText()
        for (marker in listOf("private-path","one.example","two.example","Home")) assertFalse(marker in disk)
        val restarted = makeCatalog()
        restarted.ready.await()
        assertEquals(latest,restarted.groups.value.single())
        assertNull(restarted.rollback(latest).await())
        val restored = restarted.groups.value.single()
        assertEquals(original.nodes,restored.nodes)
        assertEquals(original.usage,restored.usage)
        assertEquals(latest.lastSuccess,restored.lastSuccess)
        assertTrue(restored.autoRefresh)
        assertNull(restarted.rollback(restored).await())
        assertEquals(latest,restarted.groups.value.single())
        assertNull(restarted.remove(latest).await())
        assertFalse(file.exists())
    }

    @Test fun disabledFeedRemainsManageableAndPrivate() {
        val catalog = makeCatalog()
        runBlocking {
            assertNull(catalog.add(url,"Home").await())
            assertNull(catalog.configure(catalog.groups.value.single(),enabled = false).await())
        }
        val restarted = makeCatalog()
        runBlocking { restarted.ready.await() }
        val disabled = restarted.groups.value.single()
        assertTrue(disabled.nodes.isEmpty())
        assertEquals(1,disabled.storedCount)
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) {
                androidx.compose.foundation.layout.Column { SubscriptionRow(restarted,disabled,false) }
            }
        }
        compose.onNodeWithText("private-path",substring = true).assertDoesNotExist()
        compose.onNodeWithText("Обновлять автоматически").assertIsNotEnabled()
        compose.onNodeWithText("Использовать серверы").performClick()
        compose.waitUntil(10000) { restarted.groups.value.single().nodes.size == 1 }
        assertEquals("First",restarted.groups.value.single().nodes.single().title)
    }
}
