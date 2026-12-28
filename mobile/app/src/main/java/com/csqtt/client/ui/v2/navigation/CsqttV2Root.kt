package com.csqtt.client.ui.v2.navigation

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.BuildConfig
import com.csqtt.client.CsqttConstants
import com.csqtt.client.DEFAULT_UPDATE_CHECK_INTERVAL_HOURS
import com.csqtt.client.SettingsStore
import com.csqtt.client.SubscriptionSync
import com.csqtt.client.TunnelManager
import com.csqtt.client.UPDATE_CHECK_NEVER
import com.csqtt.client.UPDATE_DIALOG_ACTION_POSTPONED
import com.csqtt.client.UPDATE_DIALOG_ACTION_UPDATE
import com.csqtt.client.isNewerVersion
import com.csqtt.client.showRaisedToast
import com.csqtt.client.updateIntervalHoursToMillis
import com.csqtt.client.ui.v2.components.V2BottomBar
import com.csqtt.client.ui.v2.components.V2Tab
import com.csqtt.client.ui.v2.design.CsqttV2Theme
import com.csqtt.client.ui.v2.design.V2Sizes
import com.csqtt.client.ui.v2.design.V2Theme
import com.csqtt.client.ui.v2.design.V2Transitions
import com.csqtt.client.ui.v2.screens.connection.V2ConnectionScreen
import com.csqtt.client.ui.v2.screens.deploy.V2DeployScreen
import com.csqtt.client.ui.v2.screens.logs.V2LogsScreen
import com.csqtt.client.ui.v2.screens.routing.V2RoutingScreen
import com.csqtt.client.ui.v2.screens.settings.V2AboutScreen
import com.csqtt.client.ui.v2.screens.settings.V2SettingsScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val OVERLAY_SETTINGS = "settings"
private const val OVERLAY_ABOUT = "about"

@Composable
fun CsqttV2Root(
    settingsStore: SettingsStore,
    onVkAuthRequested: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val appearance by settingsStore.appearance.collectAsStateWithLifecycle(
        initialValue = com.csqtt.client.ui.v2.design.Appearance()
    )
    CsqttV2Theme(appearance) {
        val colors = V2Theme.colors
        val lifecycleOwner = LocalLifecycleOwner.current
        val participantMode by settingsStore.csqttLinkMode.collectAsStateWithLifecycle(initialValue = false)
        val tabs = remember(participantMode) {
            V2Tab.entries.filter { tab ->
                when (tab) {
                    V2Tab.Deploy -> !participantMode
                    else -> true
                }
            }
        }
        var selectedTabName by rememberSaveable { mutableStateOf(V2Tab.Connection.name) }
        val tabStateHolder = rememberSaveableStateHolder()
        var overlay by rememberSaveable { mutableStateOf<String?>(null) }
        var profilePickerRequest by rememberSaveable { mutableIntStateOf(0) }
        val version = remember { "V ${BuildConfig.VERSION_NAME.removePrefix("v")}" }
        val selectedTab = remember(tabs, selectedTabName) {
            tabs.firstOrNull { it.name == selectedTabName } ?: tabs.first()
        }

        LaunchedEffect(selectedTab) {
            selectedTabName = selectedTab.name
            if (selectedTab == V2Tab.Logs) TunnelManager.clearUnreadErrors()
        }

        LaunchedEffect(lifecycleOwner) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    SubscriptionSync.refreshDue(settingsStore)
                    delay(30_000L)
                }
            }
        }

        BackHandler(enabled = overlay != null) {
            overlay = when (overlay) {
                OVERLAY_ABOUT -> OVERLAY_SETTINGS
                else -> null
            }
        }
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(colors.canvas)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            AnimatedContent(
                targetState = overlay,
                transitionSpec = {
                    val initialDepth = when (initialState) {
                        OVERLAY_ABOUT -> 2
                        OVERLAY_SETTINGS -> 1
                        else -> 0
                    }
                    val targetDepth = when (targetState) {
                        OVERLAY_ABOUT -> 2
                        OVERLAY_SETTINGS -> 1
                        else -> 0
                    }
                    V2Transitions.overlayTransition(isDeeper = targetDepth > initialDepth)
                },
                label = "v2_overlay_transition",
                modifier = Modifier.fillMaxSize(),
            ) { currentOverlay ->
                when (currentOverlay) {
                    OVERLAY_SETTINGS -> V2SettingsScreen(
                        settingsStore = settingsStore,
                        version = version,
                        onBack = { overlay = null },
                        onAbout = { overlay = OVERLAY_ABOUT },
                        onVkAuthRequested = onVkAuthRequested,
                    )

                    OVERLAY_ABOUT -> V2AboutScreen(
                        version = version,
                        onBack = { overlay = OVERLAY_SETTINGS },
                    )

                    else -> Column(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f)) {
                            AnimatedContent(
                                targetState = selectedTab,
                                transitionSpec = { V2Transitions.tabTransition() },
                                label = "v2_tab_transition",
                                modifier = Modifier.fillMaxSize(),
                            ) { tab ->
                                tabStateHolder.SaveableStateProvider(key = tab.name) {
                                    when (tab) {
                                        V2Tab.Connection -> V2ConnectionScreen(
                                            settingsStore = settingsStore,
                                            version = version,
                                            onSettings = { overlay = OVERLAY_SETTINGS },
                                            onVersionClick = { overlay = OVERLAY_ABOUT },
                                            profilePickerRequest = profilePickerRequest,
                                            onProfilePickerRequestHandled = {
                                                profilePickerRequest = 0
                                            },
                                            onInvalidConfiguration = {
                                                selectedTabName = V2Tab.Connection.name
                                                profilePickerRequest += 1
                                            },
                                        )

                                        V2Tab.Logs -> V2LogsScreen(
                                            version = version,
                                            onSettings = { overlay = OVERLAY_SETTINGS },
                                            onVersionClick = { overlay = OVERLAY_ABOUT },
                                        )

                                        V2Tab.Deploy -> V2DeployScreen(
                                            settingsStore = settingsStore,
                                            version = version,
                                            onSettings = { overlay = OVERLAY_SETTINGS },
                                            onVersionClick = { overlay = OVERLAY_ABOUT },
                                        )

                                        V2Tab.Routing -> V2RoutingScreen(
                                            settingsStore = settingsStore,
                                            version = version,
                                            onSettings = { overlay = OVERLAY_SETTINGS },
                                            onVersionClick = { overlay = OVERLAY_ABOUT },
                                        )
                                    }
                                }
                            }
                        }
                        V2BottomBar(
                            selected = selectedTab,
                            onSelect = { tab ->
                                selectedTabName = tab.name
                            },
                            tabs = tabs,
                            modifier = Modifier,
                        )
                    }
                }
            }
        }
    }
}
