package com.csqtt.client.direct

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.CsqttApplication
import com.csqtt.client.R
import com.csqtt.client.ui.v2.design.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36],application = CsqttApplication::class)
class FeedCatalogTest {
    @Test fun backupPreservesPinnedSourcesAndRollsBackOnFailure() = runBlocking {
        val catalog = enabledCatalog()
        assertNull(catalog.add(sub,"Home",review()).await())
        val snapshot = catalog.exportFeeds()
        assertEquals(1,snapshot.length())
        snapshot.getJSONObject(0).put("label","Remote")
        val result = runCatching { catalog.restoreFeeds(snapshot) { error("Storage unavailable") } }
        assertTrue(result.isFailure)
        val again = enabledCatalog()
        again.ready.await()
        assertEquals("Home",again.groups.value.single().label)
        again.restoreFeeds(snapshot) {}
        val restored = again.groups.value.single()
        assertEquals("Remote",restored.label)
        assertEquals(digest,restored.pin)
        assertEquals(1,restored.nodes.size)
    }
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val sub = "https://192.0.2.1:2096/list/fixture-private"
    private val demo = "vless://97305c7a-89c0-4b00-8673-604f63c64f54@e.example:443?security=tls#Edge"
    private val key = SecretKeySpec(ByteArray(32) { (it+9).toByte() },"AES")
    private val digest = "AB12".repeat(16)
    private fun option(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun review(url: String = sub) = CertificateReview(stableKey(url),"192.0.2.1:2096",digest,false)
    private fun enabledCatalog() = Catalog(context, { url,pin ->
        if (pin != digest) throw review(url)
        parseContent(demo)
    }, { key })

    @Test fun previousEncryptedCatalogAndPinnedSourceSurviveRestart() = runBlocking {
        val oldUrl = "https://old.example/an-old-token"
        val id = stableKey(oldUrl)
        val plain = ByteArrayOutputStream().apply {
            DataOutputStream(this).use {
                it.writeUTF("Old source")
                it.writeUTF(oldUrl)
                it.writeLong(42L)
                it.write(demo.toByteArray())
            }
        }.toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD(id.toByteArray())
        val dir = File(context.noBackupFilesDir,"xray-feeds").apply { mkdirs() }
        File(dir,id).writeBytes(cipher.iv + cipher.doFinal(plain))
        val catalog = enabledCatalog()
        catalog.ready.await()
        val old = catalog.groups.value.single()
        assertEquals("Old source",old.label)
        assertNull(old.pin)
        val first = catalog.add(sub,"Home").await()
        assertEquals(digest,first?.review?.digest)
        assertEquals(listOf(old),catalog.groups.value)
        assertNotNull(catalog.add(sub+"other","",first?.review).await())
        assertNull(catalog.add(sub,"Home",first?.review).await())
        val group = catalog.groups.value.first()
        assertEquals(digest,group.pin)
        val data = File(dir,group.id).readText()
        for (marker in listOf(digest,"fixture-private","e.example")) assertFalse(marker in data)
        val again = enabledCatalog()
        again.ready.await()
        assertEquals(listOf(group,old),again.groups.value)
        assertNull(again.refresh(group).await())
        assertEquals(old,again.groups.value.last())
        val after = again.groups.value.first()
        assertEquals(after.id,group.id)
        assertEquals(after.pin,group.pin)
        val rotated = Catalog(context,{ url,pin ->
            check(pin == digest)
            throw CertificateReview(stableKey(url),"192.0.2.1:2096","C".repeat(64),true)
        },{ key })
        rotated.ready.await()
        assertTrue(rotated.refresh(after).await()!!.review!!.changed)
        assertEquals(after,rotated.groups.value.first())
        assertEquals(old,rotated.groups.value.last())
    }

    @Test fun errorsRedactAddressesAndDifferentiateStorage() = runBlocking {
        val broken = Catalog(context,{ url,_ -> throw SocketTimeoutException(url) },{ key })
        val issue = broken.add(sub,"").await()!!
        assertEquals(context.getString(R.string.dx_timeout),issue.message)
        assertFalse(issue.message.contains("fixture-private"))
        val noKey = Catalog(context,{ _,_ -> parseContent(demo) },{ error("No key") })
        val local = noKey.add(sub,"").await()!!
        assertEquals(context.getString(R.string.dx_save_error),local.message)
        assertTrue(noKey.groups.value.isEmpty())
    }

    @Test fun certificateConsentIsRequiredOnScreen() {
        val accepted = AtomicBoolean()
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) { CertificateDialog(review(),{}, { accepted.set(true) }) }
        }
        compose.onNodeWithText("192.0.2.1:2096").assertExists()
        compose.onNodeWithText("fixture-private",substring = true).assertDoesNotExist()
        option(R.string.dx_tls_apply).assertIsNotEnabled()
        option(R.string.dx_tls_ok).performScrollTo().performClick()
        option(R.string.dx_tls_apply).assertIsEnabled().performClick()
        assertTrue(accepted.get())
    }

    @Test fun certificatePromptCanBeCancelledAndReopenedWithoutLosingInput() {
        val catalog = enabledCatalog()
        val closed = AtomicBoolean()
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) { ImportDialog(catalog) { closed.set(true) } }
        }
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput(sub)
        fun checkPrompt(button: Int) {
            option(button).performScrollTo().performClick()
            compose.waitUntil(10000) {
                compose.onAllNodesWithText(context.getString(R.string.dx_tls_apply)).fetchSemanticsNodes().isNotEmpty()
            }
            option(R.string.dx_tls_apply).assertIsNotEnabled()
            assertTrue(catalog.groups.value.isEmpty())
        }
        checkPrompt(R.string.dx_add)
        compose.onAllNodesWithText(context.getString(R.string.root_cancel)).onLast().performClick()
        compose.waitForIdle()
        assertFalse(closed.get())
        checkPrompt(R.string.dx_retry)
        option(R.string.dx_tls_ok).performScrollTo().performClick()
        option(R.string.dx_tls_apply).performClick()
        compose.waitUntil(10000) { closed.get() }
        assertEquals(digest,catalog.groups.value.single().pin)
        assertEquals(sub,catalog.groups.value.single().url)
    }

    @Test fun inputPersistsThroughConnectionFailureAndRetry() {
        var count = 0
        val closed = AtomicBoolean()
        val catalog = Catalog(context,{ url,_ ->
            if (++count == 1) throw SocketTimeoutException(url)
            parseContent(demo)
        },{ key })
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) { ImportDialog(catalog) { closed.set(true) } }
        }
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput(sub)
        option(R.string.dx_add).performScrollTo().performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithText(context.getString(R.string.dx_retry)).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(closed.get())
        option(R.string.dx_timeout).assertExists()
        option(R.string.dx_retry).performScrollTo().performClick()
        compose.waitUntil(10000) { closed.get() }
        assertEquals(2,count)
        assertEquals(sub,catalog.groups.value.single().url)
    }
}
