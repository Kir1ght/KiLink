package com.csqtt.client

import com.csqtt.client.direct.Direct
import com.csqtt.client.direct.SessionSwitch
import com.csqtt.client.direct.DirectSession
import com.csqtt.client.direct.directNotification

import android.content.Intent
import android.app.NotificationManager
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TunVpnService : VpnService() {
    private var direct: DirectSession? = null
    @Volatile private var guard: ParcelFileDescriptor? = null
    @Volatile private var retainedVk = false
    internal val guarding get() = guard != null || retainedVk
    internal val vkReleased get() = synchronized(interfaceLock) { vpnInterface == null }

    // Install a sink before either transport is told to release its own descriptor.
    // A failed handover leaves the sink active until a successful establish or Stop.
    internal fun protectTransition(): Boolean {
        if (serviceDestroyed || !vpnMutex.tryLock()) return false
        try {
            if (guard != null) return true
            if (direct?.changingInterface == true || prepare(this) != null) return false
            val notice = directNotification("Смена подключения · трафик заблокирован")
            startForeground(413, notice)
            guard = requireNotNull(Builder().setSession("KiLink · защита").setMtu(CsqttConstants.Vpn.DEFAULT_MTU)
                .addAddress("10.231.23.3",32).addAddress("fd85:246d:3747::3",128)
                .addRoute("0.0.0.0",0).addRoute("::",0).addDnsServer("1.1.1.1")
                .addDisallowedApplication(packageName).establish())
            retainedVk = false
            stopRequested = true
            SessionSwitch.blocking.value = true
            return true
        } catch (_: Exception) {
            if (direct == null) stopForeground(STOP_FOREGROUND_REMOVE)
            return false
        } finally {
            vpnMutex.unlock()
        }
    }

    @Synchronized internal fun releaseGuard() {
        retainedVk = false
        SessionSwitch.blocking.value = false
        val previous = guard ?: return
        guard = null
        runCatching { previous.close() }
        if (direct == null) stopForeground(STOP_FOREGROUND_REMOVE)
    }
    @Volatile private var replaceFilter = false

    internal fun reloadRules() {
        direct?.let { it.reloadRules(); return }
        replaceFilter = true
    }
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)
    private val vpnMutex = Mutex()
    private val interfaceLock = Any()
    private var vpnInterface: ParcelFileDescriptor? = null
    private var sendJob: Job? = null
    @Volatile
    private var activeClientIp: String? = null
    @Volatile
    private var activeDns: String? = null
    @Volatile
    private var recoveryAttempts = 0
    @Volatile
    private var stopRequested = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var serviceDestroyed = false

    companion object {
        private const val TAG = "TunVPN"

        @Volatile
        var instance: TunVpnService? = null
            private set

        @Volatile
        var tunFd: Int = -1
            private set
    }

    // LOW_LATENCY Wi-Fi lock is active only with the screen on, so the deprecated HIGH_PERF mode is kept for the background VPN.
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "csqtt:tun_vpn_service")?.apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L)
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "csqtt:tun_vpn_wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java)
            .deleteNotificationChannel(CsqttConstants.Notifications.VPN_CHANNEL_ID)
        Log.d(TAG, "TunVpnService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == VpnService.SERVICE_INTERFACE) {
            if (!guarding && direct == null && !Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (action == Direct.SWAP && !SessionSwitch.beginRelease(intent)) {
            if (!guarding && direct == null && !Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (action == Direct.START && !intent.hasExtra("switch_generation")) {
            if (!guarding && direct == null && !Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (action == Direct.START && !SessionSwitch.accept(intent)) {
            if (!guarding && direct == null && !Direct.vkActive) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (action == Direct.STOP || action == Direct.SWAP) {
            if (action == Direct.STOP && !SessionSwitch.acceptStop(this,intent)) {
                if (direct == null && !guarding && !Direct.vkActive) stopSelf(startId)
                return if (direct != null || Direct.vkActive) START_STICKY else START_NOT_STICKY
            }
            Direct.prefs.edit().putBoolean("active",false).apply()
            direct?.finish()
            direct = null
            if (action == Direct.STOP) {
                releaseGuard()
                if (Direct.vkActive) {
                    startService(Intent(this,TunnelService::class.java).setAction("STOP"))
                } else stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (action == Direct.START || (intent == null && Direct.prefs.getBoolean("active",false))) {
            if (com.csqtt.client.direct.TrafficProfile.needsReview(this)) {
                Direct.prefs.edit().putBoolean("active",false).apply()
                if (!guarding && !Direct.vkActive) stopSelf(startId)
                return START_NOT_STICKY
            }
            if (Direct.vkActive || vpnInterface != null) {
                Direct.toast(R.string.dx_busy)
                return START_STICKY
            }
            releaseLocks()
            val auto = intent?.getBooleanExtra("fast",Direct.prefs.getBoolean("fast",true))
                ?: Direct.prefs.getBoolean("fast",true)
            val session = direct ?: DirectSession(this).also { direct = it }
            session.begin(auto)
            return START_STICKY
        }
        if (direct != null) return START_STICKY
        if (intent == null && guarding) return START_STICKY
        acquireLocks()
        if (intent == null) {
            if (TunnelManager.running.value && !stopRequested) {
                Log.i(TAG, "TunVpnService restarted by Android with null intent, recovering active VPN")
                val ip = activeClientIp
                val dns = activeDns
                if (ip != null && dns != null) {
                    serviceScope.launch {
                        startVpn(ip, dns, forceRebuild = false, reason = "android_restart")
                    }
                } else {
                    TunnelManager.reloadVpn()
                }
                return START_STICKY
            }
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            "HOLD" -> {
                if (!vkReleased && !guarding) {
                    // Even if Android rejects the new sink, keep the old descriptor.
                    if (!protectTransition()) {
                        stopRequested = true
                        retainedVk = true
                        SessionSwitch.blocking.value = true
                        startForeground(413,directNotification("VK остановлен · трафик заблокирован"))
                        return START_STICKY
                    }
                }
                if (guarding) {
                    scheduleVkStop()
                } else stopSelf(startId)
            }
            "START" -> {
                stopRequested = false
                val clientIp = intent.getStringExtra("client_ip") ?: activeClientIp ?: return START_NOT_STICKY
                val dns = intent.getStringExtra("dns") ?: activeDns ?: return START_NOT_STICKY
                val forceRebuild = intent.getBooleanExtra("force_rebuild", false)
                val isRoutingReload = intent.getBooleanExtra("is_routing_reload", false)
                val reason = intent.getStringExtra("reason") ?: "start"
                val mtu = intent.getIntExtra("mtu", CsqttConstants.Vpn.DEFAULT_MTU)
                if (!forceRebuild) recoveryAttempts = 0
                serviceScope.launch {
                    startVpn(clientIp, dns, forceRebuild, isRoutingReload, reason, mtu)
                }
            }
            "RELOAD_ROUTING" -> {
                val clientIp = intent.getStringExtra("client_ip") ?: activeClientIp ?: return START_NOT_STICKY
                val dns = intent.getStringExtra("dns") ?: activeDns ?: return START_NOT_STICKY
                val reason = intent.getStringExtra("reason") ?: "routing_reload"
                val mtu = intent.getIntExtra("mtu", CsqttConstants.Vpn.DEFAULT_MTU)
                serviceScope.launch {
                    startVpn(clientIp, dns, forceRebuild = true, isRoutingReload = true, reason = reason, mtu = mtu)
                }
            }
            "STOP" -> {
                // The controller also sends STOP during its own cleanup after HOLD.
                // Only an explicit user stop or a new interface releases the fallback.
                if (retainedVk) return START_STICKY
                stopRequested = true
                scheduleVkStop()
            }
        }

        return START_STICKY
    }

    private fun scheduleVkStop() {
        serviceScope.launch {
            vpnMutex.withLock {
                if (!stopRequested || retainedVk) return@withLock
                stopVpn()
                releaseLocks()
                if (!guarding) stopSelf()
            }
        }
    }

    private suspend fun startVpn(
        clientIp: String,
        dns: String,
        forceRebuild: Boolean,
        isRoutingReload: Boolean = false,
        reason: String = "unknown",
        mtu: Int = CsqttConstants.Vpn.DEFAULT_MTU,
    ) {
        vpnMutex.withLock {
        try {
            val serverRule = TunnelManager.activeServerRoutingRule.value
            val traffic = com.csqtt.client.direct.TrafficProfile.read(this)
            check(!traffic.review)
            val (isWhitelist, userSelected) = com.csqtt.client.direct.AppSelection.vkPackages(this, traffic, serverRule)
            val transportPackages = com.csqtt.client.direct.AppSelection.vkTransport(applicationContext)

            if (stopRequested || serviceDestroyed) return
            val existing = synchronized(interfaceLock) {
                vpnInterface?.takeIf {
                    TunRecoveryPolicy.shouldReuse(
                        hasInterface = true,
                        descriptorValid = it.fileDescriptor.valid(),
                        serviceDestroyed = serviceDestroyed,
                        forceRebuild = forceRebuild || replaceFilter,
                        activeClientIp = activeClientIp,
                        activeDns = activeDns,
                        requestedClientIp = clientIp,
                        requestedDns = dns,
                    )
                }
            }
            if (existing != null) {
                TunnelManager.updateLog(
                    "vpn_reuse",
                    "[TUN] VPN-интерфейс переиспользован без пересборки (причина вызова: $reason)",
                    24,
                )
                sendTunFd(pfd = existing, previousInterface = null, dns = dns, isRoutingReload = isRoutingReload)
                return
            }

            if (VpnService.prepare(this) != null) {
                failVpn("разрешение Android VPN не выдано")
                return
            }

            val builder = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(com.csqtt.client.direct.LinkOptions.mtu(this, mtu))
                .addAddress(clientIp, 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd85:246d:3747::2",128)
                .addRoute("::",0)
            // The IPv4-only VK client drops IPv6. IP exceptions belong in the
            // classifier; Builder.excludeRoute would also exempt DNS and DoT.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            var validDnsServers = 0
            com.csqtt.client.direct.LinkOptions.dns(dns.split(","))
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains(":") }
                .forEach { dnsServer ->
                    try {
                        builder.addDnsServer(dnsServer)
                        builder.addRoute(dnsServer, 32)
                        validDnsServers++
                    } catch (e: Exception) {
                        Log.w(TAG, "Invalid DNS server: $dnsServer", e)
                    }
                }
            if (validDnsServers == 0) {
                try {
                    builder.addDnsServer("77.88.8.8")
                    builder.addRoute("77.88.8.8", 32)
                    validDnsServers++
                } catch (_: Exception) {
                    failVpn("сервер передал некорректный DNS: $dns")
                    return
                }
            }

            if (isWhitelist) {
                val installedIncluded = userSelected
                    .filter { pkg ->
                        pkg !in transportPackages && isPackageInstalled(pkg)
                    }
                    .toSet()
                if (installedIncluded.isEmpty()) {
                    if (serverRule == null || userSelected.isNotEmpty()) {
                        failVpn("Whitelist пуст: выберите хотя бы одно установленное приложение")
                        return
                    } else {
                        // An empty server package list means a device-wide domain/IP rule.
                        // A nonempty list with no installed matches must never broaden to all apps.
                        Log.i(TAG, "Server rule applies to all applications (no package filter)")
                        try {
                            builder.addDisallowedApplication(applicationContext.packageName)
                        } catch (e: Exception) {
                            Log.e(TAG, "Unable to exclude CSQTT UID from its VPN", e)
                            failVpn("Android не разрешил исключить KiLink из собственного VPN")
                            return
                        }
                    }
                } else {
                    var includedCount = 0
                    installedIncluded.forEach { pkg ->
                        try {
                            builder.addAllowedApplication(pkg)
                            includedCount++
                        } catch (error: Exception) {
                            Log.w(TAG, "Unable to include $pkg in VPN", error)
                        }
                    }
                    if (includedCount == 0) {
                        failVpn("Android не разрешил добавить выбранные приложения в whitelist")
                        return
                    }
                }
            } else {
                try {
                    builder.addDisallowedApplication(applicationContext.packageName)
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to exclude CSQTT UID from its VPN", e)
                    failVpn("Android не разрешил исключить KiLink из собственного VPN")
                    return
                }
                userSelected
                    .filter { it != applicationContext.packageName && isPackageInstalled(it) }
                    .forEach { pkg ->
                    try { builder.addDisallowedApplication(pkg) } catch (_: Exception) {}
                }
            }

            if (stopRequested || serviceDestroyed) return
            val pfd = builder.establish()
            if (pfd == null) {
                Log.e(TAG, "VPN permission not granted")
                failVpn("Не удалось создать VPN. Повторите подключение в KiLink и подтвердите запрос VPN, если он появится.")
                return
            }

            var previousInterface: ParcelFileDescriptor? = null
            val accepted = synchronized(interfaceLock) {
                if (serviceDestroyed) {
                    false
                } else {
                    previousInterface = vpnInterface
                    vpnInterface = pfd
                    replaceFilter = false
                    tunFd = pfd.fd
                    activeClientIp = clientIp
                    activeDns = dns
                    true
                }
            }
            if (!accepted) {
                pfd.close()
                return
            }
            releaseGuard()
            sendJob?.cancel()
            if (!isRoutingReload) {
                runCatching { setUnderlyingNetworks(null) }
            }
            Log.d(TAG, "VPN interface established: IP=$clientIp DNS=$dns fd=$tunFd (reason: $reason)")

            sendTunFd(pfd, previousInterface, dns, isRoutingReload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN: ${e.message}", e)
            failVpn(e.message ?: e.javaClass.simpleName)
        }
        }
    }

    private fun sendTunFd(
        pfd: ParcelFileDescriptor,
        previousInterface: ParcelFileDescriptor? = null,
        dns: String? = null,
        isRoutingReload: Boolean = false,
    ) {
        sendJob?.cancel()
        if (previousInterface !== pfd) runCatching { previousInterface?.close() }
        sendJob = serviceScope.launch {
            var success = false
            for (i in 1..60) {
                val socket = android.net.LocalSocket()
                try {
                    socket.connect(android.net.LocalSocketAddress(vkTunSocketName, android.net.LocalSocketAddress.Namespace.ABSTRACT))
                    check(socket.peerCredentials.uid == android.os.Process.myUid())
                    socket.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
                    socket.outputStream.write(1)
                    socket.outputStream.flush()
                    socket.soTimeout = 3_000
                    if (socket.inputStream.read() != 1) {
                        throw IllegalStateException("Rust-клиент не подтвердил TUN-интерфейс")
                    }
                    Log.d(TAG, "Sent TUN fd to Rust client successfully")
                    success = true
                    recoveryAttempts = 0
                    if (isRoutingReload) {
                        TunnelManager.onRoutingUpdated()
                    } else {
                        TunnelManager.onVpnInterfaceReady(dns)
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "Failed to connect to Rust client UDS, retrying: ${e.message}")
                    delay(500)
                } finally {
                    runCatching { socket.close() }
                }
            }
            if (!success) {
                Log.e(TAG, "Could not send TUN fd to Rust client after 60 retries")
                if (!dns.isNullOrBlank()) {
                    TunnelManager.updateLog(
                        "vpn_dns_delivery_error_$dns",
                        "[SERVER] DNS не применён: ${dnsProfileName(dns)} — Rust-клиент не принял TUN-интерфейс",
                        99,
                        true,
                    )
                }
                recoverAfterFdFailure(pfd)
            }
        }
    }

    private suspend fun recoverAfterFdFailure(failedInterface: ParcelFileDescriptor) {
        val recoveryConfig = synchronized(interfaceLock) {
            if (vpnInterface !== failedInterface || serviceDestroyed) {
                null
            } else {
                activeClientIp?.let { ip -> activeDns?.let { dns -> ip to dns } }
            }
        } ?: return
        if (recoveryAttempts >= 3) {
            TunnelManager.onVpnRecoverableFailure(
                "не удалось передать TUN fd Rust-клиенту после повторных попыток",
                VpnFailureKind.TunFdDeliveryFailed,
            )
            delay(2000L)
            recoveryAttempts = 0
        } else {
            recoveryAttempts++
            delay(500L * recoveryAttempts)
        }
        if (!stopRequested && !serviceDestroyed) {
            serviceScope.launch { startVpn(recoveryConfig.first, recoveryConfig.second, forceRebuild = false, reason = "fd_delivery_failed") }
        }
    }

    private fun failVpn(message: String) {
        if ((vpnInterface != null || guarding) && !serviceDestroyed && !stopRequested) {
            TunnelManager.updateLog("vpn_retry","[VPN] Интерфейс сохранён. Повтор настройки: $message",99,true)
            serviceScope.launch { delay(2000); if (!stopRequested && !serviceDestroyed) TunnelManager.reloadVpn() }
            return
        }
        stopRequested = true
        stopVpn()
        releaseLocks()
        TunnelManager.onVpnTerminalFailure(message, VpnFailureKind.TunEstablishFailed)
    }

    private fun stopVpn() {
        sendJob?.cancel()
        sendJob = null
        val hadVpn = synchronized(interfaceLock) {
            val existed = vpnInterface != null
            try {
                vpnInterface?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing VPN interface: ${e.message}")
            }
            vpnInterface = null
            tunFd = -1
            activeClientIp = null
            activeDns = null
            existed
        }
        TunnelManager.onVpnInterfaceStopped()
        if (hadVpn) TunnelManager.updateLog("vpn_stop", "[TUN] VPN-интерфейс закрыт", 22, level = LogLevel.LOG)
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun refreshUnderlyingNetworks() {
        runCatching { setUnderlyingNetworks(null) }
    }

    override fun onDestroy() {
        val unexpected = !stopRequested && TunnelManager.running.value
        serviceDestroyed = true
        serviceJob.cancel()
        releaseGuard()
        if (direct != null) direct?.finish(explicit = false) else stopVpn()
        direct = null
        releaseLocks()
        instance = null
        if (unexpected) {
            TunnelManager.onVpnRecoverableFailure(
                "VPN-служба была остановлена Android",
                VpnFailureKind.ServiceDestroyed,
            )
        }
        super.onDestroy()
    }

    override fun onRevoke() {
        // Binder may deliver this off the main thread. Order it with onStartCommand.
        serviceScope.launch(Dispatchers.Main.immediate) {
            if (serviceDestroyed || instance !== this@TunVpnService) return@launch
            if (runCatching { prepare(this@TunVpnService) == null }.getOrDefault(false)) return@launch
            finishRevoked()
        }
    }

    private fun finishRevoked() {
        if (direct != null) {
            direct?.finish(failed = true)
            stopSelf()
            return
        }
        stopRequested = true
        serviceDestroyed = true
        serviceJob.cancel()
        stopVpn()
        releaseLocks()
        instance = null
        TunnelManager.onVpnTerminalFailure(
            "разрешение Android VPN было отозвано",
            VpnFailureKind.PermissionRevoked,
        )
        stopSelf()
    }
}
