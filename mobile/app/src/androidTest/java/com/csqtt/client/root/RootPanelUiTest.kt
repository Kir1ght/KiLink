package com.csqtt.client.root

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.ui.v2.design.*
import com.csqtt.client.ui.v2.screens.connection.V2ConnectionScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RootPanelUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun option(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun apnOptions() {
        option(R.string.auto_apn_title).performScrollTo().assertIsDisplayed().assertHasClickAction().assertIsOff()
        for (res in listOf(R.string.root_apn_none, R.string.root_apn_pap,
                R.string.root_apn_chap, R.string.root_apn_both)) {
            option(res).performScrollTo().assertIsDisplayed().assertHasClickAction()
        }
    }

    @Test fun connectionScreenHidesApnWithoutRootConsent() {
        compose.setContent {
            val ctx = LocalContext.current
            val store = androidx.compose.runtime.remember { SettingsStore(ctx) }
            CsqttV2Theme(Appearance(mode = Brightness.DARK)) {
                V2ConnectionScreen(store, "V 2.0.0-r4", {}, {})
            }
        }
        if (!RootAccess.allowed) compose.onNodeWithText("SIM и APN").assertDoesNotExist()
        compose.onNodeWithText("Root TUN",substring = true).assertDoesNotExist()
    }

    @Test fun compactScreenKeepsApnControls() {
        compose.setContent {
            CsqttV2Theme(Appearance(mode = Brightness.LIGHT)) {
                Box(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                    RootPanel()
                }
            }
        }
        apnOptions()
        compose.onNodeWithText("Root TUN",substring = true).assertDoesNotExist()
    }
}
