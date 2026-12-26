package com.csqtt.client

import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.SessionSwitch
import kotlinx.coroutines.withContext

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.csqtt.client.root.AutoApn
import com.csqtt.client.root.MobileRecoveryPolicy
import com.csqtt.client.root.recoveryDelayMs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.HttpURLConnection
import java.net.URL

private const val TUNNEL_NOTIFICATION_CHANNEL_ID = CsqttConstants.Notifications.TUNNEL_CHANNEL_ID
private const val TUNNEL_NOTIFICATION_ID = CsqttConstants.Notifications.TUNNEL_NOTIFICATION_ID
private const val NOTIFICATION_MIN_REBUILD_INTERVAL_MS = 5_000L
// Network callbacks drive the Wi-Fi auto-pause; this poll is only a safety net. The pause now lasts as long as the
// phone stays on Wi-Fi (hours), so a 1 s poll woke the app every second for all of it.
private const val AUTO_PAUSE_WIFI_RECONCILE_MS = 15_000L
private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1_000L
private const val WAKE_LOCK_RENEWAL_WINDOW_MS = 60 * 1_000L
private const val VK_PROBE_CONNECT_TIMEOUT_MS = 3_000
private const val VK_PROBE_READ_TIMEOUT_MS = 3_000
private const val VK_API_URL = "https://api.vk.ru/"
private data class ResolvedVkHashes(
    val value: String,
    val allowWorkerRedistribution: Boolean,
    val mode: String = CsqttConstants.VkAutoHash.MODE_MANUAL,
    val accessToken: String = "",
)

class TunnelService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Default)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockExpiresAtElapsedMs = 0L
    private var wifiLock: WifiManager.WifiLock? = null
    private var updateJob: Job? = null
    private var startJob: Job? = null
    @Volatile
    private var startGeneration = 0L
    private var lastNotificationText: String? = null
    private var lastNotificationPostElapsedMs = 0L
    @Volatile
    private var isStopping = false
    @Volatile
    private var resourcesReleased = false
    private var foregroundStarted = false
    private lateinit var connectivityManager: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        private fun changed() {
            routeSignal()
            if (autoPauseOnWifiEnabled || autoPausedForWifi) requestWifiAutoPauseReconciliation()
        }
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = changed()
    }
    private var airplaneModeReceiver: BroadcastReceiver? = null
    private val mobilePolicy = MobileRecoveryPolicy()
    private val routeChanged = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var vkRecoveryJob: Job? = null
    private var autoPauseSettingsJob: Job? = null
    private var autoPauseWifiWatchJob: Job? = null
    private var domainRoutingSettingsJob: Job? = null
    private val autoPauseMutex = Mutex()
    private val wifiNetworkLock = Any()
    private val physicalWifiNetworks = mutableSetOf<Network>()
    @Volatile
    private var autoPauseOnWifiEnabled = false
    @Volatile
    private var autoPauseWifiSsids: Set<String> = emptySet()
    @Volatile
    private var autoPauseRequested = false
    @Volatile
    private var autoPausedForWifi = false

    override fun onCreate() {
        super.onCreate()
        TunnelManager.activeScope = serviceScope
        createNotificationChannel()

        acquireWakeLock()
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        registerAirplaneModeReceiver()
        registerPhysicalNetworkCallback()
        serviceScope.launch {
            TunnelManager.waitingForNetwork.collect { paused -> if (paused) ensureRecovery() }
        }
        serviceScope.launch {
            TunnelManager.trafficConfirmed.collect { connected ->
                if (connected) recordWorkingNetwork()
            }
        }
        observeAutoPauseOnWifi()
        observeDomainRoutingSettings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if ((intent == null || intent.action == "START") && com.csqtt.client.direct.TrafficProfile.needsReview(this)) {
            if (intent != null) com.csqtt.client.direct.TrafficProfile.warn(this)
            if (!Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == "START" && !SessionSwitch.accept(intent)) {
            if (!Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (Direct.active && (intent == null || intent.action == "START")) {
            TunnelManager.starting.value = false
            Direct.toast(R.string.dx_busy)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent == null) {
            return if (restoreTunnel()) START_STICKY else START_NOT_STICKY
        }

        when (intent.action) {
            "START" -> {
                if (isStopping) return START_NOT_STICKY
                isStopping = false
                resourcesReleased = false
                startJob?.cancel()
                val requestGeneration = ++startGeneration
                TunnelManager.clearLogs()
                autoPauseRequested = true
                TunnelManager.starting.value = true
                val notification = createNotification("Запуск...")
                if (!tryStartPersistentForeground(notification, "запуск VPN")) {
                    TunnelManager.starting.value = false
                    stopSelf()
                    return START_NOT_STICKY
                }

                com.csqtt.client.direct.deviceEvent("vk_start","[VK] Запуск транспорта")
                val intentGenId = intent.getLongExtra("generation_id", 0L)
                val intentSalt = intent.getStringExtra("session_salt") ?: ""

                startJob = serviceScope.launch {
                    try {
                        val store = SettingsStore(applicationContext)
                        val profile = store.activeProfile.first()
                        if (profile != intent.getIntExtra("switch_profile",profile)) {
                            launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel() }
                            return@launch
                        }
                        watchProfile(store,profile,requestGeneration)
                        autoPauseOnWifiEnabled = store.autoPauseOnWifi.first()
                        autoPauseWifiSsids = store.autoPauseWifiSsids.first()
                        TunnelManager.isLoggingEnabled = store.loggingEnabled.first()
                        if (reconcileWifiAutoPause()) {
                            TunnelManager.starting.value = false
                            return@launch
                        }
                        if (!isCurrentStart(requestGeneration)) return@launch
                        val genId = store.reserveConnectionGeneration(intentGenId)
                        val salt = if (intentSalt.isNotBlank() && genId == intentGenId) {
                            intentSalt
                        } else {
                            newTunnelSessionId()
                        }

                        val requestedWorkers = intent.getIntExtra("workers_per_hash", 18)
                        val requestedVkAuthMode = sanitizeVkAuthMode(intent.getStringExtra("vk_auth_mode"))
                        val intentHashes = intent.getStringExtra("vk_hashes") ?: ""
                        val hashesFromLink = intent.getBooleanExtra("vk_hashes_from_link", false)
                        val linkAccessToken = intent.getStringExtra("vk_access_token")
                            .orEmpty()
                            .takeIf { intent.getBooleanExtra("vk_token_from_link", false) && it.isNotBlank() }
                        val configuredHashMode = store.vkHashMode.first()
                        val vkAuthMode = when {
                            hashesFromLink && requestedVkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_CALLS
                            linkAccessToken != null -> {
                                if (configuredHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS) {
                                    CsqttConstants.VkAuth.MODE_AUTO_JS
                                } else {
                                    if (requestedVkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS) CsqttConstants.VkAuth.MODE_CALLS else requestedVkAuthMode
                                }
                            }
                            else -> requestedVkAuthMode
                        }
                        val accountAutoJs = vkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS
                        val extraWorkers = !accountAutoJs && store.extraWorkers.first()
                        val maxWorkers = WorkerCountPolicy.defaultMaximum(extraWorkers)
                        val workersPerHash = WorkerCountPolicy.normalize(requestedWorkers, maximum = maxWorkers)
                        TunnelManager.isLoggingEnabled = store.loggingEnabled.first()
                        if (accountAutoJs) {
                            store.saveVkAuthMode(CsqttConstants.VkAuth.MODE_AUTO_JS)
                        } else if (hashesFromLink && requestedVkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS) {
                            store.saveVkAuthMode(CsqttConstants.VkAuth.MODE_CALLS)
                        }
                        if (!awaitVkNetwork(requestGeneration)) {
                            TunnelManager.starting.value = false
                            return@launch
                        }
                        if (!isCurrentStart(requestGeneration)) return@launch
                        val resolvedHashes = if (hashesFromLink && linkAccessToken == null && !accountAutoJs) {
                            ResolvedVkHashes(intentHashes, false)
                        } else {
                            resolveAutoHashes(
                                store,
                                intentHashes,
                                workersPerHash,
                                when {
                                    accountAutoJs -> CsqttConstants.VkAutoHash.MODE_AUTO_JS
                                    linkAccessToken != null -> CsqttConstants.VkAutoHash.MODE_AUTO_API
                                    else -> null
                                },
                                linkAccessToken,
                                tokenFromLink = linkAccessToken != null,
                            )
                        }
                        if (resolvedHashes == null) {
                            TunnelManager.starting.value = false
                            TunnelManager.updateLog(
                                "vk_auto_calls_error",
                                "Авто-режим: не удалось создать звонки VK (нет access token или ошибка VK)",
                                99,
                                true,
                            )
                            launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true) }
                            return@launch
                        }

                        val domainWhite = store.domainIsWhitelist.first()
                        val domainList = if (domainWhite) store.directDomainsWhite.first() else store.directDomainsBlack.first()
                        val ipWhite = store.ipIsWhitelist.first()
                        val ipList = if (ipWhite) store.directIpsWhite.first() else store.directIpsBlack.first()
                        val hasDomains = if (domainWhite) domainList.isNotBlank() else (domainList.isNotBlank() || store.templateDomainsEnabled.first() || store.excludeRuZonesEnabled.first())
                        val effectiveDomainEnabled = hasDomains   // the list is the switch, same as IP
                        val hasIps = ipList.isNotBlank()
                        val effectiveIpEnabled = hasIps   // the list is the switch (TunVpnService)

                        val params = TunnelParams(
                            peer = intent.getStringExtra("peer") ?: "",
                            vkHashes = resolvedHashes.value,
                            secondaryVkHash = intent.getStringExtra("secondary_vk_hash") ?: "",
                            workersPerHash = workersPerHash,
                            port = intent.getIntExtra("port", 0),
                            sni = intent.getStringExtra("sni") ?: "",
                            connectionPassword = intent.getStringExtra("connection_password") ?: "",
                            protocol = intent.getStringExtra("protocol") ?: "udp",
                            vkAuthMode = vkAuthMode,
                            captchaMode = sanitizeCaptchaMode(intent.getStringExtra("captcha_mode")),
                            captchaSolveMethod = intent.getStringExtra("captcha_solve_method") ?: "auto",
                            fingerprint = intent.getStringExtra("fingerprint") ?: "firefox",
                            clientIds = intent.getStringExtra("client_ids") ?: CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS,
                            obfsMode = intent.getStringExtra("obfs_mode")
                                ?.takeIf { it == "unified" }
                                ?: CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
                            turnTransport = intent.getStringExtra("turn_transport")
                                ?.takeIf { it == CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS }
                                ?: CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT,
                            srtpMode = sanitizeSrtpMode(intent.getStringExtra("srtp_mode")),
                            customTurnIps = intent.getStringExtra("custom_turn_ips") ?: "",
                            generationId = genId,
                            sessionSalt = salt,
                            allowHashRedistribution = resolvedHashes.allowWorkerRedistribution,
                            vkHashMode = resolvedHashes.mode,
                            vkAccessToken = resolvedHashes.accessToken,
                            domainRoutingEnabled = effectiveDomainEnabled,
                            domainIsWhitelist = domainWhite,
                            excludeRuZones = if (domainWhite) false else store.excludeRuZonesEnabled.first(),
                            templateDomains = if (domainWhite) false else store.templateDomainsEnabled.first(),
                            directDomains = domainList,
                            ipRoutingEnabled = effectiveIpEnabled,
                            ipIsWhitelist = ipWhite,
                            directIps = ipList,
                        )
                        launch(Dispatchers.Main) {
                            if (isCurrentStart(requestGeneration)) startTunnel(params)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("TunnelService", "Unable to prepare tunnel start", e)
                        TunnelManager.updateLog(
                            "service_start_error",
                            "Ошибка подготовки VPN-сервиса: ${e.message ?: e.javaClass.simpleName}",
                            99,
                            true,
                        )
                        TunnelManager.starting.value = false
                        launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true) }
                    }
                }
            }
            "SWAP" -> if (SessionSwitch.beginRelease(intent)) stopTunnel(finishVkCalls = true)
                else if (!Direct.vkActive) stopSelf(startId)
            "INTERNAL_STOP" -> stopTunnel(finishVkCalls = true)
            "STOP", "DISCONNECT" -> {
                SessionSwitch.stop(this)
                stopTunnel(finishVkCalls = true)
            }
            CsqttConstants.General.ACTION_RESTART_WHEN_VK_REACHABLE -> ensureRecovery(refresh = true)
            CsqttConstants.General.ACTION_VERIFY_VK_REACHABILITY -> ensureRecovery()
            CsqttConstants.General.ACTION_RECOVER_VK_CALL -> {
                recoverUnavailableVkCall(
                    intent.getStringExtra(CsqttConstants.General.EXTRA_UNAVAILABLE_VK_HASH).orEmpty(),
                )
            }
            "DEPLOY_START" -> {
                try {
                    isStopping = false
                    resourcesReleased = false
                    val notification = createNotification("Установка на сервер...", "DEPLOY_CANCEL", "Отменить")
                    startPersistentForeground(notification)
                    prepareForDeploy()
                    acquireWakeLock()
                } catch (e: Exception) {
                    DeployManager.writeError(
                        "Deploy foreground service error (${e.javaClass.simpleName}): ${e.message}\n" +
                            e.stackTraceToString().take(1200)
                    )
                    TunnelManager.addDeployErrorLog(
                        "Не удалось запустить сервис установки: ${e.message?.take(120) ?: e.javaClass.simpleName}"
                    )
                    DeployManager.stopDeploy("Не удалось запустить сервис установки: ${e.message?.take(120)}")
                    runCatching { releaseTunnelResources() }
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    foregroundStarted = false
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            "DEPLOY_CANCEL" -> {
                com.csqtt.client.DeployManager.writeError("✗ Установка отменена пользователем")
                com.csqtt.client.DeployManager.stopDeploy("error: Отменена пользователем")
                if (TunnelManager.running.value) {
                    lastNotificationText = null
                    lastNotificationPostElapsedMs = 0L
                    updateNotification(buildTunnelNotificationText())
                } else {
                    stopTunnel()
                }
            }
            "DEPLOY_STOP" -> {
                if (!TunnelManager.running.value) {
                    stopTunnel()
                } else {
                    updateNotification("Туннель активен")
                }
            }
            "RESTORE_NOTIFICATION" -> {
                if (foregroundStarted && !isStopping) {
                    lastNotificationText = null
                    lastNotificationPostElapsedMs = 0L
                    updateNotification(currentNotificationText())
                }
            }
        }
        return START_STICKY
    }

    private var profileJob: Job? = null
    private fun watchProfile(store: SettingsStore, profile: Int, generation: Long) {
        profileJob?.cancel()
        profileJob = serviceScope.launch {
            store.activeProfile.first { it != profile }
            withContext(Dispatchers.Main) {
                if (isCurrentStart(generation)) {
                    TunnelManager.updateLog("vk_profile_changed","[VK] Профиль изменён · прежний запуск отменён",20,false)
                    stopTunnel(finishVkCalls = true)
                }
            }
        }
    }

    private fun restoreTunnel(): Boolean {
        if (com.csqtt.client.direct.TrafficProfile.needsReview(this)) return false
        if (isStopping || !serviceJob.isActive) return false
        startJob?.cancel()
        val requestGeneration = ++startGeneration
        isStopping = false
        resourcesReleased = false
        TunnelManager.starting.value = true
        val notification = createNotification("Восстановление соединения...")
        if (!tryStartPersistentForeground(notification, "восстановление VPN")) {
            TunnelManager.starting.value = false
            stopSelf()
            return false
        }

        val appContext = applicationContext
        startJob = serviceScope.launch {
            try {
                val store = SettingsStore(appContext)
                watchProfile(store,store.activeProfile.first(),requestGeneration)

                val wasRunning = store.tunnelWasRunning.first()
                if (!wasRunning) {
                    Log.d("TunnelService", "restoreTunnel: tunnelWasRunning=false, автостарт отменён — чужой VPN не нужно убивать")
                    launch(Dispatchers.Main) { stopTunnel() }
                    return@launch
                }
                autoPauseRequested = true
                autoPauseOnWifiEnabled = store.autoPauseOnWifi.first()
                autoPauseWifiSsids = store.autoPauseWifiSsids.first()
                TunnelManager.isLoggingEnabled = store.loggingEnabled.first()
                if (reconcileWifiAutoPause()) return@launch

                val source = resolveConnectionSource(store)
                if (source == null) {
                    TunnelManager.updateLog(
                        "connection_source_error",
                        "[ПОДКЛЮЧЕНИЕ] Не удалось разобрать сохранённую ссылку или найти адрес сервера. Откройте настройки подключения.",
                        99,
                        true,
                    )
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                    }
                    return@launch
                }
                if (
                    !store.csqttLinkMode.first() &&
                    store.connectionPasswordState.first().state == StoredSecretState.Unreadable
                ) {
                    TunnelManager.updateLog(
                        "connection_secret_unreadable",
                        "[ПОДКЛЮЧЕНИЕ] Не удалось прочитать сохранённый пароль подключения. Откройте настройки и введите его заново.",
                        99,
                        true,
                    )
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                    }
                    return@launch
                }
                val genId = store.reserveConnectionGeneration()
                val salt = newTunnelSessionId()
                val requestedVkAuthMode = sanitizeVkAuthMode(store.vkAuthMode.first())
                TunnelManager.isLoggingEnabled = store.loggingEnabled.first()
                val configuredHashMode = store.vkHashMode.first()
                val vkAuthMode = when {
                    source.hashesFromLink && requestedVkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_CALLS
                    source.tokenFromLink -> {
                        if (configuredHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS) {
                            CsqttConstants.VkAuth.MODE_AUTO_JS
                        } else {
                            if (requestedVkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS) CsqttConstants.VkAuth.MODE_CALLS else requestedVkAuthMode
                        }
                    }
                    else -> requestedVkAuthMode
                }
                val accountAutoJs = vkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS
                val workersPerHash = WorkerCountPolicy.normalize(
                    store.workersPerHash.first(),
                    maximum = WorkerCountPolicy.defaultMaximum(
                        extraWorkers = !accountAutoJs && store.extraWorkers.first(),
                    ),
                )
                if (!awaitVkNetwork(requestGeneration)) {
                    TunnelManager.starting.value = false
                    return@launch
                }
                if (!isCurrentStart(requestGeneration)) return@launch
                val restoredHashes = when {
                    source.hashesFromLink && !source.tokenFromLink && !accountAutoJs -> ResolvedVkHashes(source.hashes, false)
                    else -> resolveAutoHashes(
                        store,
                        source.hashes,
                        workersPerHash,
                        when {
                            accountAutoJs -> CsqttConstants.VkAutoHash.MODE_AUTO_JS
                            source.tokenFromLink -> CsqttConstants.VkAutoHash.MODE_AUTO_API
                            else -> null
                        },
                        source.vkAccessToken.takeIf { source.tokenFromLink },
                        tokenFromLink = source.tokenFromLink,
                    )
                }
                val domainWhite = store.domainIsWhitelist.first()
                val domainList = if (domainWhite) store.directDomainsWhite.first() else store.directDomainsBlack.first()
                val ipWhite = store.ipIsWhitelist.first()
                val ipList = if (ipWhite) store.directIpsWhite.first() else store.directIpsBlack.first()
                val ipRouting = ipList.isNotBlank()   // the list is the switch (TunVpnService)

                val params = TunnelParams(
                    peer = source.peer,
                    vkHashes = restoredHashes?.value ?: "",
                    secondaryVkHash = store.secondaryVkHash.first(),
                    workersPerHash = workersPerHash,
                    port = 0,
                    sni = store.sni.first(),
                    connectionPassword = source.password,
                    obfsMode = store.obfsMode.first(),
                    turnTransport = store.turnTransport.first(),
                    srtpMode = sanitizeSrtpMode(store.srtpMode.first()),
                    customTurnIps = store.customTurnIps.first(),
                    vkAuthMode = vkAuthMode,
                    captchaMode = sanitizeCaptchaMode(store.captchaMode.first()),
                    captchaSolveMethod = store.captchaSolveMethod.first(),
                    fingerprint = store.selectedFingerprint.first(),
                    clientIds = store.activeClientIds.first(),
                    generationId = genId,
                    sessionSalt = salt,
                    allowHashRedistribution = restoredHashes?.allowWorkerRedistribution == true,
                    vkHashMode = restoredHashes?.mode ?: CsqttConstants.VkAutoHash.MODE_MANUAL,
                    vkAccessToken = restoredHashes?.accessToken.orEmpty(),
                    domainRoutingEnabled = domainList.isNotBlank() ||
                        (!domainWhite && store.templateDomainsEnabled.first()) ||
                        (!domainWhite && store.excludeRuZonesEnabled.first()),
                    domainIsWhitelist = domainWhite,
                    excludeRuZones = if (domainWhite) false else store.excludeRuZonesEnabled.first(),
                    templateDomains = if (domainWhite) false else store.templateDomainsEnabled.first(),
                    directDomains = domainList,
                    ipRoutingEnabled = ipRouting,
                    ipIsWhitelist = ipWhite,
                    directIps = ipList,
                )
                if (
                    params.peer.isNotEmpty() &&
                    (
                        params.vkHashes.isNotEmpty() ||
                            params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS
                    )
                ) {
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) startTunnel(params)
                    }
                } else {
                    TunnelManager.updateLog(
                        "connection_credentials_error",
                        "[ПОДКЛЮЧЕНИЕ] В ссылке и настройках нет действующих VK-хэшей или VK-токена.",
                        99,
                        true,
                    )
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TunnelService", "Unable to restore tunnel", e)
                TunnelManager.updateLog(
                    "service_restore_error",
                    "Ошибка восстановления VPN: ${e.message ?: e.javaClass.simpleName}",
                    99,
                    true,
                )
                launch(Dispatchers.Main) {
                    if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                }
            }
        }
        return true
    }

    private suspend fun resolveAutoHashes(
        store: SettingsStore,
        fallbackHashes: String,
        workersPerHash: Int,
        forcedMode: String? = null,
        accessTokenOverride: String? = null,
        tokenFromLink: Boolean = false,
    ): ResolvedVkHashes? {
        return when (val mode = forcedMode ?: store.vkHashMode.first()) {
            CsqttConstants.VkAutoHash.MODE_AUTO_API -> {
                val token = accessTokenOverride ?: store.vkAccessToken.first()
                val result = VkAutoCallsManager.startAutoCalls(
                    token,
                    workersPerHash,
                    tokenFromLink = tokenFromLink,
                )
                    ?: return null
                ResolvedVkHashes(
                    result.hashes,
                    result.needsWorkerRedistribution,
                    mode,
                )
            }

            CsqttConstants.VkAutoHash.MODE_AUTO_JS -> {
                val token = accessTokenOverride ?: store.vkAccessToken.first()
                if (token.isBlank()) return null
                ResolvedVkHashes(
                    "",
                    true,
                    mode,
                    token,
                )
            }

            else -> ResolvedVkHashes(fallbackHashes, false)
        }
    }

    private fun recoverUnavailableVkCall(hash: String) {
        if (hash.isBlank()) {
            TunnelManager.completeVkCallRecovery()
            return
        }
        val request = startGeneration
        val generation = TunnelManager.liveGeneration
        fun current() = generation != null && isCurrentStart(request) && canRecover() &&
            generation == TunnelManager.liveGeneration
        serviceScope.launch {
            var restartScheduled = false
            try {
                if (!current()) return@launch
                val previous = TunnelManager.getCurrentParams() ?: return@launch
                val store = SettingsStore(applicationContext)
                val vkHashMode = store.vkHashMode.first()
                val source = resolveConnectionSource(store) ?: return@launch
                if (vkHashMode == CsqttConstants.VkAutoHash.MODE_MANUAL && !source.tokenFromLink) {
                    return@launch
                }
                val accountAutoJs = previous.vkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS ||
                    (source.tokenFromLink && vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS)
                val workers = WorkerCountPolicy.normalize(
                    store.workersPerHash.first(),
                    maximum = WorkerCountPolicy.defaultMaximum(
                        extraWorkers = !accountAutoJs && store.extraWorkers.first(),
                    ),
                )
                val resolved = when {
                    accountAutoJs -> resolveAutoHashes(
                        store,
                        fallbackHashes = "",
                        workersPerHash = workers,
                        forcedMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS,
                        accessTokenOverride = source.vkAccessToken.takeIf { source.tokenFromLink },
                        tokenFromLink = source.tokenFromLink,
                    )
                    vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_API || source.tokenFromLink -> resolveAutoHashes(
                        store,
                        fallbackHashes = source.hashes,
                        workersPerHash = workers,
                        forcedMode = if (source.tokenFromLink) CsqttConstants.VkAutoHash.MODE_AUTO_API else null,
                        accessTokenOverride = source.vkAccessToken.takeIf { source.tokenFromLink },
                        tokenFromLink = source.tokenFromLink,
                    )
                    else -> ResolvedVkHashes(source.hashes, false)
                } ?: return@launch
                if (resolved.value.isBlank() && resolved.mode != CsqttConstants.VkAutoHash.MODE_AUTO_JS) {
                    launch(Dispatchers.Main) { if (current()) TunnelManager.stop() }
                    return@launch
                }
                val nextGeneration = store.reserveConnectionGeneration(
                    proposed = if (previous.generationId == Long.MAX_VALUE) {
                        Long.MAX_VALUE
                    } else {
                        previous.generationId + 1
                    },
                )
                val next = previous.copy(
                    peer = source.peer,
                    vkHashes = resolved.value,
                    workersPerHash = workers,
                    connectionPassword = source.password,
                    vkAuthMode = if (accountAutoJs) CsqttConstants.VkAuth.MODE_AUTO_JS else previous.vkAuthMode,
                    generationId = nextGeneration,
                    sessionSalt = newTunnelSessionId(),
                    allowHashRedistribution = resolved.allowWorkerRedistribution,
                    vkHashMode = resolved.mode,
                    vkAccessToken = resolved.accessToken,
                )
                withContext(Dispatchers.Main) {
                    if (current()) {
                        TunnelManager.start(applicationContext, next, isSwitching = true)
                        restartScheduled = true
                    }
                }
            } finally {
                if (!restartScheduled) TunnelManager.completeVkCallRecovery()
            }
        }
    }

    private fun tryStartPersistentForeground(notification: Notification, operation: String): Boolean {
        return try {
            startPersistentForeground(notification)
            true
        } catch (e: Exception) {
            Log.e("TunnelService", "Foreground service rejected during $operation", e)
            TunnelManager.updateLog(
                "foreground_start_error",
                "Android заблокировал foreground-сервис ($operation): ${e.message ?: e.javaClass.simpleName}",
                99,
                true,
            )
            false
        }
    }

    private fun isCurrentStart(generation: Long): Boolean =
        generation == startGeneration && !isStopping && serviceJob.isActive

    private fun startTunnel(params: TunnelParams) {
        if (isStopping || !serviceJob.isActive) return
        autoPauseRequested = true
        if (autoPauseOnWifiEnabled && wifiConnectedForAutoPause()) {
            serviceScope.launch { reconcileWifiAutoPause() }
            return
        }
        updateNotification("Подключение...")
        acquireWakeLock()
        acquireWifiLock()

        CaptchaWebViewManager.onTunnelStart(applicationContext)

        serviceScope.launch {
            runCatching { SettingsStore(applicationContext).saveTunnelWasRunning(true) }
        }

        mobilePolicy.connected(null)
        TunnelManager.start(this, params)
        if (Direct.switchWifi.value != null) Direct.watch(this)
        TunnelManager.scope.launch(Dispatchers.Main) {
            VkAutoCallsManager.replayPendingLogs()
        }
        startStatsUpdater()
    }

    private fun registerPhysicalNetworkCallback() {
        runCatching { connectivityManager.registerDefaultNetworkCallback(defaultCallback) }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                routeSignal()
                requestWifiAutoPauseReconciliation()
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                updatePhysicalWifiNetwork(network, capabilities)
                requestWifiAutoPauseReconciliation()
                routeSignal()
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = routeSignal()
            override fun onLost(network: Network) {
                forgetPhysicalWifiNetwork(network)
                requestWifiAutoPauseReconciliation()
                routeSignal()
            }
        }
        networkCallback = callback
        runCatching {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                callback,
            )
        }.onFailure {
            Log.w("TunnelService", "Unable to register physical network callback", it)
            networkCallback = null
        }
    }

    @Volatile private var observedRoute: VkRoute? = null

    @Synchronized private fun routeSignal() {
        val route = vkRoute()
        if (route != observedRoute) {
            observedRoute = route
            mobilePolicy.resetEvidence()
            routeChanged.trySend(Unit)
        }
        val bound = TunnelManager.processRoute ?: return
        if (canRecover() && bound != route) {
            TunnelManager.suspendForNoNetwork(physicalNetworkPauseReason(isAirplaneModeOn()))
        }
    }

    private fun probe(network: Network, address: String): Boolean {
        val at = SystemClock.elapsedRealtime()
        val ok = probeVkRequest { network.openConnection(URL(address)) as HttpURLConnection } == true
        if (address == VK_API_URL) {
            TunnelManager.updateLog("vk_probe", "[NET] API VK · network=${network.networkHandle} · " +
                (if (ok) "ответ" else "нет ответа") + " · ${SystemClock.elapsedRealtime() - at} мс", 20, false)
        }
        return ok
    }

    private fun probeVkRequest(open: () -> HttpURLConnection): Boolean? {
        val connection = runCatching(open).getOrNull() ?: return null
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = VK_PROBE_CONNECT_TIMEOUT_MS
            connection.readTimeout = VK_PROBE_READ_TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            isVkProbeHttpResponse(connection.responseCode)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun awaitVkNetwork(generation: Long): Boolean {
        var failures = 0
        if (!isCurrentStart(generation)) return false
        TunnelManager.routePermit.reset()
        while (kotlin.coroutines.coroutineContext.isActive && isCurrentStart(generation)) {
            val route = vkRoute()
            val ready = route != null && probe(route.network, VK_API_URL)
            if (!kotlin.coroutines.coroutineContext.isActive || !isCurrentStart(generation)) return false
            if (route != vkRoute()) continue
            if (ready) {
                TunnelManager.routePermit.issue(route, SystemClock.elapsedRealtime())
                TunnelManager.networkHint.value = ""
                return true
            }
            diagnose(route)
            if (!isCurrentStart(generation)) return false
            updateNotification("Ожидание сети и API VK")
            withTimeoutOrNull(recoveryDelayMs(++failures)) { routeChanged.receive() }
        }
        return false
    }

    // Control probes can veto APN recovery but never authorize a VK start.
    private fun diagnose(route: VkRoute?): Boolean {
        val vk = route != null && probe(route.network, "https://vk.ru/")
        val control = route?.cellular == true && !vk && probe(route.network, "https://www.yota.ru/")
        if (route != vkRoute()) return true
        val reason = when {
            route == null -> "Нет пригодного физического маршрута по умолчанию"
            vk -> "vk.ru отвечает, API VK недоступен"
            control -> "Yota отвечает, VK недоступен"
            else -> "Нет ответа от проверенных узлов; причина неизвестна"
        }
        if (!isStopping) {
            TunnelManager.networkHint.value = reason
            TunnelManager.updateLog("probe", "[NET] $reason · network=${route?.network?.networkHandle}", 20, false)
        }
        return vk || control
    }

    private fun canRecover() = !isStopping && !autoPausedForWifi && TunnelManager.running.value &&
        !TunnelManager.stopping.value

    private fun physicalDefault() = vkRoute()?.network

    private fun recordWorkingNetwork() {
        if (!canRecover() || TunnelManager.waitingForNetwork.value ||
            TunnelManager.activeWorkers.value <= 0 || !TunnelManager.vpnReady.value) return
        if (!TunnelManager.trafficConfirmed.value || TunnelManager.processRoute != vkRoute()) return
        val active = physicalDefault() ?: return
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return
        val mobile = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        mobilePolicy.connected(if (mobile) SubscriptionManager.getDefaultDataSubscriptionId() else null)
    }

    private fun mobileSession(sim: Int): Boolean = runCatching {
        if (sim < 0 || !canRecover() || Direct.active || SessionSwitch.pending.value != null || !mobilePolicy.matches(sim) ||
            SubscriptionManager.getDefaultDataSubscriptionId() != sim ||
            isAirplaneModeOn() || hasPhysicalWifiNetwork()) return@runCatching false
        val active = connectivityManager.activeNetwork
        if (active != null) {
            val caps = connectivityManager.getNetworkCapabilities(active) ?: return@runCatching false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) return@runCatching false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@runCatching false
        }
        getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim).dataEnabledOrNull() == true
    }.getOrDefault(false)

    private fun considerApn(network: Network?, otherHostResponded: Boolean) {
        if (network == null || otherHostResponded || !AutoApn.available(applicationContext) ||
            TunnelManager.activeWorkers.value != 0) {
            mobilePolicy.resetEvidence()
            return
        }
        val sim = SubscriptionManager.getDefaultDataSubscriptionId()
        if (!mobilePolicy.failed(SystemClock.elapsedRealtime(), sim, mobileSession(sim))) return
        serviceScope.launch(Dispatchers.IO) {
            AutoApn.tryAlternative(
                applicationContext, sim,
                mobileSession = { mobileSession(sim) },
                stillOffline = {
                    TunnelManager.waitingForNetwork.value && TunnelManager.activeWorkers.value == 0 &&
                        physicalDefault() == network
                },
                healthy = {
                    !TunnelManager.waitingForNetwork.value && TunnelManager.activeWorkers.value > 0 &&
                        TunnelManager.vpnReady.value && TunnelManager.trafficConfirmed.value &&
                        TunnelManager.processRoute == vkRoute() && physicalDefault() != null
                },
            )
        }
    }

    @Synchronized
    private fun ensureRecovery(refresh: Boolean = false) {
        if (!canRecover() || vkRecoveryJob?.isActive == true) return
        if (!TunnelManager.waitingForNetwork.value && TunnelManager.activeWorkers.value > 0) return
        val job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            TunnelManager.updateLog("recovery_start", "[NET] Начата проверка маршрута", 20, false)
            var failures = 0
            while (isActive && canRecover()) {
                if (!TunnelManager.waitingForNetwork.value && TunnelManager.activeWorkers.value > 0) break
                val generation = TunnelManager.liveGeneration
                val route = vkRoute()
                val ready = route != null && probe(route.network, VK_API_URL)
                if (!isActive || !canRecover() || generation != TunnelManager.liveGeneration) break
                if (route != vkRoute()) continue
                if (ready) {
                    mobilePolicy.resetEvidence()
                    if (!TunnelManager.routePermit.issue(route, SystemClock.elapsedRealtime())) {
                        val hint = "API отвечает, у клиента нет маршрута. Ожидание смены сети или ручного запуска."
                        TunnelManager.networkHint.value = hint
                        TunnelManager.updateLog("route_blocked", "[NET] $hint", 20, true)
                        withTimeoutOrNull(15_000L) { routeChanged.receive() }
                        continue
                    }
                    TunnelManager.networkHint.value = ""
                    val paused = TunnelManager.waitingForNetwork.value
                    val changed = generation != null && TunnelManager.processRoute != route
                    TunnelManager.onPhysicalNetworkAvailable(resumeChild = !changed)
                    if (generation != null && changed) {
                        TunnelManager.restartForNetworkSwap(applicationContext, generation)
                    } else if (generation != null && (paused || refresh)) {
                        if (paused) delay(1500)
                        if (isActive && canRecover() && route == vkRoute()) {
                            TunnelManager.restartAfterVkRecovery(applicationContext, generation)
                        }
                    }
                    break
                }
                if (!TunnelManager.waitingForNetwork.value && TunnelManager.activeWorkers.value > 0) break
                TunnelManager.suspendForNoNetwork(physicalNetworkPauseReason(isAirplaneModeOn()))
                TunnelManager.routePermit.offline()
                val otherReady = diagnose(route)
                if (!isActive || !canRecover() || generation != TunnelManager.liveGeneration) break
                if (route != vkRoute()) continue
                considerApn(route?.network, otherReady)
                failures++
                val wait = mobilePolicy.nextDelay(recoveryDelayMs(failures), SystemClock.elapsedRealtime())
                withTimeoutOrNull(wait) { routeChanged.receive() }
            }
        }
        vkRecoveryJob = job
        job.invokeOnCompletion {
            synchronized(this@TunnelService) {
                if (vkRecoveryJob === job) vkRecoveryJob = null
            }
        }
        job.start()
    }

    private fun registerAirplaneModeReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_AIRPLANE_MODE_CHANGED) return
                if (isAirplaneModeOn() && vkRoute() == null) {
                    TunnelManager.suspendForNoNetwork(physicalNetworkPauseReason(true))
                }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.isSuccess
        if (registered) airplaneModeReceiver = receiver
    }

    private fun isAirplaneModeOn(): Boolean =
        runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)

    private fun stopTunnel(finishVkCalls: Boolean = false) {
        startJob?.cancel()
        startJob = null
        startGeneration++
        if (isStopping) return
        isStopping = true
        TunnelManager.networkHint.value = ""
        TunnelManager.stopping.value = true
        vkRecoveryJob?.cancel()
        stopWifiAutoPauseWatch()
        autoPauseRequested = false
        TunnelManager.starting.value = false
        updateJob?.cancel()
        serviceScope.launch {
            // An in-flight pause can be suspended in DataStore/manager cleanup.
            // Finish manual shutdown after it; the final persisted intent is off.
            autoPauseMutex.withLock {
                autoPausedForWifi = false
                TunnelManager.leaveWifiAutoPause()
                runCatching { SettingsStore(applicationContext).saveTunnelWasRunning(false) }
                releaseTunnelResources(finishVkCalls)
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
                stopSelf()
            }
        }
    }

    private fun prepareForDeploy() {
        updateJob?.cancel()
        updateJob = null
        CaptchaWebViewManager.onTunnelStop()
        TunnelManager.stop(notifyController = false)
        releaseWifiLock()
    }

    private fun releaseTunnelResources(finishVkCalls: Boolean = false) {
        if (resourcesReleased) return
        resourcesReleased = true
        stopWifiAutoPauseWatch()
        CaptchaWebViewManager.onTunnelStop()
        if (finishVkCalls) VkAutoCallsManager.finishActiveCalls()
        TunnelManager.stop(finishVkCalls, notifyController = false)
        releaseWakeLock()
        releaseWifiLock()
    }

    private fun observeAutoPauseOnWifi() {
        autoPauseSettingsJob?.cancel()
        autoPauseSettingsJob = serviceScope.launch {
            val store = SettingsStore(applicationContext)
            combine(store.autoPauseOnWifi, store.autoPauseWifiSsids) { enabled, ssids ->
                enabled to ssids
            }.collect { (enabled, ssids) ->
                // Changing the network selection while paused must re-evaluate immediately:
                // if the current Wi-Fi is no longer selected, the tunnel should resume.
                autoPauseOnWifiEnabled = enabled
                autoPauseWifiSsids = ssids
                reconcileWifiAutoPause()
            }
        }
    }

    private fun observeDomainRoutingSettings() {
        domainRoutingSettingsJob?.cancel()
        domainRoutingSettingsJob = serviceScope.launch {
            val store = SettingsStore(applicationContext)
            // UPDATE_DOMAINS replaces the whole Rust config. Sending only domain fields used to
            // reset IP routing on every domain change, and the legacy `directDomains` alias is
            // always the black list, so a whitelist was pushed back as a blacklist.
            val domainsFlow = combine(
                store.excludeRuZonesEnabled,
                store.templateDomainsEnabled,
                store.domainIsWhitelist,
                store.directDomainsBlack,
                store.directDomainsWhite,
            ) { excludeRu, template, domainWhite, blackDomains, whiteDomains ->
                DomainPrefs(excludeRu, template, domainWhite, blackDomains, whiteDomains)
            }
            val ipsFlow = combine(
                store.ipIsWhitelist,
                store.directIpsBlack,
                store.directIpsWhite,
            ) { ipWhite, blackIps, whiteIps ->
                IpPrefs(ipWhite, blackIps, whiteIps)
            }
            var previousRoutes: Set<String>? = null
            var rebuild: Job? = null
            combine(domainsFlow, ipsFlow) { domains, ips ->
                buildDomainRoutingUpdate(domains, ips)
            }.distinctUntilChanged().collect { update ->
                val routes = update.excludedRoutes()
                val changed = previousRoutes != null && previousRoutes != routes
                previousRoutes = routes
                if (TunnelManager.running.value && !TunnelManager.serverRoutingActive.value) {
                    if (com.csqtt.client.direct.TrafficProfile.read(applicationContext).enabled) return@collect
                    TunnelManager.updateDomainRouting(
                        enabled = update.enabled,
                        excludeRuZones = update.excludeRuZones,
                        templateDomains = update.templateDomains,
                        directDomains = update.directDomains,
                        isWhitelist = update.isWhitelist,
                        ipRoutingEnabled = update.ipRoutingEnabled,
                        ipIsWhitelist = update.ipIsWhitelist,
                        directIps = update.directIps,
                    )
                    // Both the settings editor and imports can change OS-level exclusions.
                    // Coalesce writes to mode + lists, and never revive an obsolete session.
                    if (changed) {
                        rebuild?.cancel()
                        val generation = startGeneration
                        rebuild = launch {
                            delay(200)
                            if (isCurrentStart(generation) && TunnelManager.vpnReady.value &&
                                !TunnelManager.serverRoutingActive.value) TunnelManager.reloadVpn()
                        }
                    }
                }
            }
        }
    }

    private fun requestWifiAutoPauseReconciliation() {
        serviceScope.launch {
            reconcileWifiAutoPause()
        }
    }

    private suspend fun reconcileWifiAutoPause(): Boolean = runWifiAutoPauseTransition(serviceScope) {
        autoPauseMutex.withLock {
            if (isStopping) return@withLock autoPausedForWifi
            when (
                wifiAutoPauseAction(
                    enabled = autoPauseOnWifiEnabled,
                    wifiConnected = wifiConnectedForAutoPause(),
                    desiredRunning = autoPauseRequested,
                    paused = autoPausedForWifi,
                )
            ) {
                WifiAutoPauseAction.PAUSE -> enterWifiAutoPause()
                WifiAutoPauseAction.RESUME -> resumeFromWifiAutoPause()
                WifiAutoPauseAction.NONE -> Unit
            }
            autoPausedForWifi
        }
    }

    private suspend fun enterWifiAutoPause() {
        if (!autoPauseRequested || !autoPauseOnWifiEnabled || !wifiConnectedForAutoPause()) return
        autoPausedForWifi = true
        updateJob?.cancel()
        updateJob = null
        vkRecoveryJob?.cancel()
        vkRecoveryJob = null
        startJob?.cancel()
        startJob = null
        startGeneration++
        CaptchaWebViewManager.onTunnelStop()
        val completed = completeWifiAutoPause(
            isRequested = { autoPauseRequested && !isStopping },
            saveRunningIntent = { SettingsStore(applicationContext).saveTunnelWasRunning(true) },
            pauseDataPlane = { TunnelManager.pauseForWifi() },
        )
        if (!completed) return
        releaseWakeLock()
        releaseWifiLock()
        updateNotification("Ожидание. Автопауза при Wi-Fi")
        startWifiAutoPauseWatch()
    }

    private fun resumeFromWifiAutoPause() {
        if (!autoPausedForWifi || !autoPauseRequested || isStopping) return
        autoPausedForWifi = false
        stopWifiAutoPauseWatch()
        TunnelManager.leaveWifiAutoPause()
        acquireWakeLock()
        TunnelManager.updateLog(
            "wifi_auto_resume",
            "[NET] Автопауза Wi-Fi завершена · восстановление подключения",
            2,
            false,
            LogLevel.NET,
        )
        updateNotification("Подключение...")
        if (!restoreTunnel()) stopTunnel()
    }

    private fun startWifiAutoPauseWatch() {
        if (autoPauseWifiWatchJob?.isActive == true) return
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (autoPausedForWifi && autoPauseRequested && isActive) {
                    delay(AUTO_PAUSE_WIFI_RECONCILE_MS)
                    reconcileWifiAutoPause()
                }
            } finally {
                if (autoPauseWifiWatchJob === coroutineContext[Job]) {
                    autoPauseWifiWatchJob = null
                }
            }
        }
        autoPauseWifiWatchJob = job
        job.start()
    }

    private fun stopWifiAutoPauseWatch() {
        autoPauseWifiWatchJob?.cancel()
        autoPauseWifiWatchJob = null
    }

    private fun updatePhysicalWifiNetwork(network: Network, capabilities: NetworkCapabilities) {
        val physicalWifi = hasPhysicalWifiCapability(capabilities)
        synchronized(wifiNetworkLock) {
            if (physicalWifi) {
                physicalWifiNetworks.add(network)
            } else {
                physicalWifiNetworks.remove(network)
            }
        }
    }

    private fun forgetPhysicalWifiNetwork(network: Network) {
        synchronized(wifiNetworkLock) {
            physicalWifiNetworks.remove(network)
        }
    }

    private fun wifiConnectedForAutoPause(): Boolean {
        val route = vkRoute() ?: return false
        if (route.cellular || connectivityManager.getNetworkCapabilities(route.network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return false
        val selected = autoPauseWifiSsids
        return selected.isEmpty() || com.csqtt.client.direct.pauseOnSsid(selected,currentWifiSsid())
    }

    @Suppress("DEPRECATION")
    private fun currentWifiSsid(): String? {
        if (ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager ?: return null
        val raw = runCatching { wifiManager.connectionInfo?.ssid }.getOrNull() ?: return null
        val ssid = raw.trim().removeSurrounding("\"")
        return ssid.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }

    private fun hasPhysicalWifiNetwork(): Boolean {
        synchronized(wifiNetworkLock) {
            return physicalWifiNetworks.isNotEmpty()
        }
    }

    private fun hasPhysicalWifiCapability(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    private fun sanitizeCaptchaMode(mode: String?): String {
        return when (mode?.lowercase()) {
            "auto" -> "auto"
            "rjs" -> "rjs"
            "wv" -> "wv"
            else -> "auto"
        }
    }

    private fun sanitizeVkAuthMode(mode: String?): String {
        return when (mode?.lowercase()) {
            CsqttConstants.VkAuth.MODE_CAPTCHA -> CsqttConstants.VkAuth.MODE_CAPTCHA
            CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_AUTO_JS
            else -> CsqttConstants.VkAuth.MODE_CALLS
        }
    }

    private fun sanitizeSrtpMode(mode: String?): String {
        return when (mode?.lowercase()) {
            CsqttConstants.SrtpMode.WRAP -> CsqttConstants.SrtpMode.WRAP
            CsqttConstants.SrtpMode.DTLS -> CsqttConstants.SrtpMode.DTLS
            else -> CsqttConstants.SrtpMode.AUTO
        }
    }

    private fun acquireWakeLock() {
        val now = SystemClock.elapsedRealtime()
        if (wakeLock?.isHeld == true && now < wakeLockExpiresAtElapsedMs - WAKE_LOCK_RENEWAL_WINDOW_MS) return
        if (wakeLock?.isHeld == true) wakeLock?.release()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "csqtt:tunnel_cpu"
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        wakeLockExpiresAtElapsedMs = now + WAKE_LOCK_TIMEOUT_MS
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager

        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "csqtt:wifi_perf").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLock = null
        wakeLockExpiresAtElapsedMs = 0L
    }

    private fun releaseWifiLock() {
        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
        }
        wifiLock = null
    }

    private fun startStatsUpdater() {
        updateJob?.cancel()
        updateJob = serviceScope.launch(Dispatchers.Main) {
            var wasEverUp = TunnelManager.running.value || TunnelManager.processStartedAtMs > 0L
            val startedAt = SystemClock.elapsedRealtime()
            delay(1000)
            while (isActive) {
                val running = TunnelManager.running.value
                wasEverUp = wasEverUp || running || TunnelManager.processStartedAtMs > 0L
                if (running) {
                    routeSignal()
                    if (TunnelManager.waitingForNetwork.value) ensureRecovery()
                    acquireWakeLock()
                    acquireWifiLock()
                }
                if (
                    TunnelServicePolicy.shouldStop(
                        wasEverRunning = wasEverUp,
                        running = running,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                        pausedForWifi = autoPausedForWifi,
                    )
                ) {
                    stopTunnel()
                    break
                }
                // The traffic numbers in the notification are read only with the screen on: redrawing it with the
                // screen off costs a notification post every few seconds for nothing. The next tick after the screen
                // comes on brings it up to date.
                if (screenInteractive()) updateNotification(currentNotificationText())
                delay(2000)
            }
        }
    }

    private fun currentNotificationText(): String {
        return buildTunnelNotificationText()
    }

    private fun buildTunnelNotificationText(): String {
        if (TunnelManager.waitingForNetwork.value) return getString(R.string.auto_network_wait)
        if (!TunnelManager.vpnReady.value || TunnelManager.activeWorkers.value == 0) return "Подключение…"
        if (!TunnelManager.trafficConfirmed.value) return "TUN готов · ожидание трафика"
        val statsText = TunnelManager.stats.value.trim()
        return when {
            statsText.isEmpty() -> "Туннель активен"
            statsText == "Ожидание данных..." -> "Туннель активен"
            else -> statsText
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            TUNNEL_NOTIFICATION_CHANNEL_ID,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Уведомление о работе туннеля"
            setShowBadge(false)

            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun createNotification(text: String, actionName: String = "STOP", actionTitle: String = "Отключить"): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this, if (actionName == "STOP") 1 else 2,
            Intent(this, TunnelService::class.java).apply { action = actionName },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val restoreIntent = PendingIntent.getService(
            this, 3,
            Intent(this, TunnelService::class.java).apply { action = "RESTORE_NOTIFICATION" },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, TUNNEL_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_c)
            .setOngoing(true)
            .setLocalOnly(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, actionTitle, stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setWhen(0L)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setDeleteIntent(restoreIntent)
            .build()
            .also {
                it.flags = it.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_FOREGROUND_SERVICE
            }
    }

    private fun startPersistentForeground(notification: Notification) {
        notification.flags = notification.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_FOREGROUND_SERVICE
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(TUNNEL_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(TUNNEL_NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun updateNotification(text: String) {
        if (lastNotificationText == text && isNotificationVisible()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastNotificationText != null &&
            now - lastNotificationPostElapsedMs < NOTIFICATION_MIN_REBUILD_INTERVAL_MS
        ) {
            return
        }
        lastNotificationText = text
        lastNotificationPostElapsedMs = now
        val notification = createNotification(text)
        if (foregroundStarted) {
            getSystemService(NotificationManager::class.java).notify(TUNNEL_NOTIFICATION_ID, notification)
        } else {
            startPersistentForeground(notification)
        }
    }

    private fun screenInteractive(): Boolean =
        runCatching { (getSystemService(POWER_SERVICE) as PowerManager).isInteractive }.getOrDefault(true)

    private fun isNotificationVisible(): Boolean {
        return runCatching {
            getSystemService(NotificationManager::class.java)
                .activeNotifications
                .any { it.id == TUNNEL_NOTIFICATION_ID }
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        isStopping = true
        startJob?.cancel()
        startJob = null
        startGeneration++
        autoPauseSettingsJob?.cancel()
        autoPauseSettingsJob = null
        domainRoutingSettingsJob?.cancel()
        domainRoutingSettingsJob = null
        stopWifiAutoPauseWatch()
        updateJob?.cancel()
        vkRecoveryJob?.cancel()
        vkRecoveryJob = null
        releaseTunnelResources(finishVkCalls = true)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        serviceJob.cancel()
        runCatching { connectivityManager.unregisterNetworkCallback(defaultCallback) }
        networkCallback?.let { callback ->
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        airplaneModeReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        airplaneModeReceiver = null
        synchronized(wifiNetworkLock) {
            physicalWifiNetworks.clear()
        }
        TunnelManager.activeScope = TunnelManager.scope
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

internal data class DomainPrefs(
    val excludeRuZones: Boolean,
    val templateDomains: Boolean,
    val isWhitelist: Boolean,
    val black: String,
    val white: String,
)

internal data class IpPrefs(
    val isWhitelist: Boolean,
    val black: String,
    val white: String,
)

internal data class DomainRoutingUpdate(
    val enabled: Boolean,
    val excludeRuZones: Boolean,
    val templateDomains: Boolean,
    val directDomains: String,
    val isWhitelist: Boolean,
    val ipRoutingEnabled: Boolean,
    val ipIsWhitelist: Boolean,
    val directIps: String,
) {
    fun excludedRoutes(): Set<String> = if (ipIsWhitelist || !ipRoutingEnabled) emptySet()
        else directIps.split(',', ' ', '\t', '\n', '\r').filter(String::isNotBlank).toSet()
}

/** Maps the stored routing block to one complete UPDATE_DOMAINS payload (Rust replaces the config). */
internal fun buildDomainRoutingUpdate(domains: DomainPrefs, ips: IpPrefs): DomainRoutingUpdate {
    val directDomains = if (domains.isWhitelist) domains.white else domains.black
    val directIps = if (ips.isWhitelist) ips.white else ips.black
    return DomainRoutingUpdate(
        enabled = if (domains.isWhitelist) {
            directDomains.isNotBlank()
        } else {
            directDomains.isNotBlank() || domains.templateDomains || domains.excludeRuZones
        },
        excludeRuZones = if (domains.isWhitelist) false else domains.excludeRuZones,
        templateDomains = if (domains.isWhitelist) false else domains.templateDomains,
        directDomains = directDomains,
        isWhitelist = domains.isWhitelist,
        ipRoutingEnabled = directIps.isNotBlank(),
        ipIsWhitelist = ips.isWhitelist,
        directIps = directIps,
    )
}
