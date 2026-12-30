package com.csqtt.client.direct

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.csqtt.client.MainActivity
import com.csqtt.client.R
import com.csqtt.client.TunVpnService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong

internal fun Context.directNotification(text: String, watch: Boolean = false): android.app.Notification {
    val channel = if (watch) "xray_wifi" else "xray_tunnel"
    val title = getString(if (watch) R.string.dx_watch else R.string.dx_tile)
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(channel,title,NotificationManager.IMPORTANCE_LOW))
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val intent = Intent(this, MainActivity::class.java).setAction(Direct.OPEN)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val builder = NotificationCompat.Builder(this,channel).setContentTitle(title).setContentText(text)
        .setSmallIcon(R.drawable.ic_xray_vpn).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this,402,intent,flags))
    if (!watch) {
        val control = Intent(this,TunVpnService::class.java).setAction(Direct.STOP)
        builder.addAction(0,getString(R.string.dx_stop),PendingIntent.getService(this,403,control,flags))
    }
    return builder.build()
}

private data class Target(val network: Network?, val version: Long)
private const val ID = 413

/** A burst of callbacks must neither restart the core nor postpone a real handover forever. */
internal class StableUplink<T> {
    private var candidate: T? = null
    private var since: Long? = null

    fun accept(current: T?, observed: T?, now: Long): Boolean {
        if (current == null || current == observed) {
            since = null
            return true
        }
        if (since == null || candidate != observed) {
            since = now
            candidate = observed
        }
        return now - requireNotNull(since) >= if (observed == null) 1800L else 900L
    }
}

internal class DirectSession(private val service: TunVpnService) {
    private val context = service.applicationContext
    private val manager = service.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val version = AtomicLong()
    private val target = MutableStateFlow<Target?>(null)
    private val core = CoreProcess(context,primary = true)
    private val reserve = CoreProcess(context)
    private var opening = false
    internal val changingInterface get() = synchronized(this) { opening }
    private var mtu = 1280
    private val interfaceRetry = RetryWindow()
    private val restarts = RetryWindow()
    private val heartbeatGate = HeartbeatGate()
    private var requestedNode: String? = null
    @Volatile private var liveNetwork: Network? = null
    private var standby: Pair<Node,Sample?>? = null
    private var nextStandby = 0L
    @Volatile private var closed = false
    @Volatile private var fast = false
    @Volatile private var tun: ParcelFileDescriptor? = null
    private var lastNotification = 0
    private var lastEvent: String? = null
    private var startBytes: IoPoint? = null
    private var nextSwitch = 0L

    private val uplink = StableUplink<Network>()
    private var recheck: Job? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update()
        override fun onLost(network: Network) = update()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update()
        private var pending: Job? = null
        @Synchronized private fun update() {
            if (closed) return
            if (pending?.isActive == true) return
            pending = scope.launch { delay(200); signal() }
        }
    }

    @Synchronized private fun signal() {
        if (closed || opening || tun == null) return
        val active = context.physical()
        val previous = target.value
        if (previous != null && previous.version == version.get() &&
            !uplink.accept(liveNetwork ?: previous.network, active, SystemClock.elapsedRealtime())) {
            if (recheck?.isActive != true) recheck = scope.launch {
                delay(950)
                synchronized(this@DirectSession) {
                    recheck = null
                    signal()
                }
            }
            return
        }
        val connected = Direct.status.value.stage == Stage.ONLINE
        if (active != null && previous?.version == version.get() && connected && core.mobile) {
            if (liveNetwork != active) {
                liveNetwork = active
                runCatching { service.setUnderlyingNetworks(arrayOf(active)) }
                deviceEvent("xray_roam","[XRAY] Новые подключения переведены на текущую сеть")
            }
            return
        }
        if (previous?.network != active && connected) {
            deviceEvent("xray_network", if (active == null) "[XRAY] Физическая сеть потеряна"
                else "[XRAY] Смена физической сети")
            show(if (active == null) Stage.WAIT else Stage.SELECTING)
        }
        liveNetwork = active
        target.value = Target(active,version.get())
    }

    @Synchronized private fun show(stage: Stage, node: Node? = null, delay: Int? = null) {
        if (closed) return
        val status = Status(stage,node,delay)
        Direct.status.value = status
        record(stage,node,delay)
        if (lastNotification != status.caption) {
            lastNotification = status.caption
            runCatching { service.getSystemService(NotificationManager::class.java)
                .notify(ID,service.directNotification(service.getString(status.caption))) }
        }
    }

    // Whitelist only bounded app-generated metadata. Never log the JSON, subscription URL, profile
    // title, IP, credentials, raw core stderr, or destination names.
    private fun record(stage: Stage, node: Node? = null, ms: Int? = null) {
        val mode = if (fast) "AUTO" else "DIRECT"
        val proto = node?.protocol?.lowercase()?.takeIf { it in setOf("vless","vmess","trojan","shadowsocks","socks","http","hysteria") }
        val details = listOfNotNull(proto, ms?.takeIf { it >= 0 }?.let { "$it мс" }).joinToString(" · ")
        val line = "[$mode] " + service.getString(Status(stage).caption) + if (details.isEmpty()) "" else " · $details"
        if (line != lastEvent) {
            lastEvent = line
            deviceEvent("xray_" + stage.name.lowercase(),line,stage == Stage.FAILED || stage == Stage.BLOCKED)
        }
    }

    @Synchronized fun begin(auto: Boolean) {
        if (closed) return
        val selected = if (auto) null else Direct.selected.value
        val running = Direct.status.value
        if ((opening || tun != null) && fast == auto && requestedNode == selected) return
        requestedNode = selected
        Direct.backend.value = if (auto) Mode.AUTO else Mode.MANUAL
        fast = auto
        // Changing how the next connection is chosen need not interrupt this one.
        if (tun != null && !opening && running.stage == Stage.ONLINE && core.alive() &&
            Direct.available(Direct.backend.value).any { it.key == running.node?.key }) {
            Direct.prefs.edit().putBoolean("fast",auto).apply()
            return
        }
        show(Stage.STARTING)
        try {
            if (tun == null && !opening) {
                service.startForeground(ID,service.directNotification(service.getString(R.string.dx_start)))
                startBytes = runCatching { IoPoint.now() }.getOrNull()
                opening = true
                scope.launch { openInterface() }
                observe()
            }
            Direct.prefs.edit().putBoolean("active",true).putBoolean("fast",auto).apply()
            version.incrementAndGet()
            signal()
        } catch (_: Exception) {
            if (tun != null || service.guarding) {
                show(Stage.BLOCKED)
            } else {
                finish(failed = true)
                service.stopSelf()
            }
        }
    }

    @Synchronized fun reloadRules() {
        if (closed) return
        version.incrementAndGet()
        show(Stage.BLOCKED)
        target.value = null
        core.stop()
        if (!opening) {
            opening = true
            scope.launch { openInterface() }
        }
    }

    private suspend fun openInterface() {
        val generation = version.get()
        try {
            val apps = AppSelection.xray(context)
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                if (closed) return
                if (version.get() != generation) {
                    scope.launch { openInterface() }
                    return
                }
                openVpn(apps)
                interfaceRetry.reset()
                opening = false
                signal()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                if (!closed) {
                    if (generation != version.get()) {
                        scope.launch { openInterface() }
                        return@withContext
                    }
                    val reason = when {
                        VpnService.prepare(service) != null -> R.string.dx_permission
                        e is IllegalArgumentException -> R.string.xr_apps_error
                        else -> R.string.dx_failed
                    }
                    if (interfaceRetry.first) {
                        deviceEvent("xray_interface_error",service.getString(reason),true)
                        Direct.toast(reason)
                    }
                    if (tun == null && !service.guarding) {
                        finish(failed = true)
                        service.stopSelf()
                    } else {
                        show(Stage.BLOCKED)
                        val wait = interfaceRetry.failure()
                        scope.launch { delay(wait); openInterface() }
                    }
                }
            }
        }
    }

    // The service owns this descriptor until explicit stop, revoke or service destruction.
    // Only the child process is replaced on a failed health check or network change.
    private fun openVpn(apps: AppSelection) {
        check(VpnService.prepare(service) == null)
        // Keep this descriptor open throughout handovers, validation and child crashes.
        mtu = LinkOptions.mtu(context,1360)
        val builder = service.Builder().setSession(service.getString(R.string.dx_tile))
            .setMtu(mtu).setBlocking(false)
            .addAddress("10.231.23.1",32).addAddress("fd85:246d:3747::1",128)
            .addRoute("0.0.0.0",0).addRoute("::",0)
        LinkOptions.dns(listOf("1.1.1.1","9.9.9.9")).forEach { builder.addDnsServer(it) }
        apps.filter(builder,service.packageName)
        val old = tun
        tun = requireNotNull(builder.establish())
        service.releaseGuard()
        runCatching { old?.close() }
    }

    private fun observe() {
        val uplinks = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { manager.registerNetworkCallback(uplinks, callback) }
        scope.launch {
            Direct.catalog.ready.await()
            target.collectLatest { request ->
                if (request == null) return@collectLatest
                Pings.stopManual()
                try {
                    if (request.network == null) {
                        show(Stage.WAIT)
                        return@collectLatest
                    }
                    runCatching { service.setUnderlyingNetworks(arrayOf(request.network)) }
                    runSession(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onCoreFailure()
                    dropReserve()
                    delay(10000)
                    version.incrementAndGet()
                    signal()
                } finally {
                    dropReserve()
                    core.stop()
                }
            }
        }
        scope.launch {
            Direct.catalog.ready.await()
            combine(Direct.catalog.groups, Direct.autoPolicy) { groups, policy -> groups to policy }.collect { (groups, policy) ->
                val current = Direct.status.value
                val node = current.node ?: return@collect
                if ((fast && !policy.accepts(node)) || groups.none { group -> group.nodes.any { it.key == node.key } }) {
                    deviceEvent("xray_catalog","[XRAY] Текущий сервер исключён из списка")
                    version.incrementAndGet()
                    signal()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(12000)
                signal()
            }
        }
    }

    internal fun onCoreFailure() {
        core.stop()
        show(Stage.BLOCKED)
    }

    private fun dropReserve() {
        reserve.stop()
        standby = null
        nextStandby = 0L
    }

    private fun eligible(net: Network, nodes: List<Node>): List<Node> {
        if (!Options.on("quarantine")) return nodes
        val now = SystemClock.elapsedRealtime()
        return nodes.filter { history.allowed(net.networkHandle,it.key,now) }
    }

    private fun ranked(net: Network, nodes: List<Node>, scores: Map<Endpoint,Sample>): List<Node> {
        val list = candidates(nodes,scores)
        if (!Options.on("rating")) return list
        return list.sortedBy { history.cost(net.networkHandle,it.key,scores[it.address]?.ms) }
    }

    private fun failure(net: Network, key: String) {
        val quarantine = Options.on("quarantine")
        if (context.physical() == net && (quarantine || Options.on("rating")))
            history.failure(net.networkHandle,key,SystemClock.elapsedRealtime(),quarantine)
    }

    private suspend fun prepareReserve(net: Network, current: Node) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextStandby) return
        nextStandby = now + 60_000
        val pool = eligible(net,Direct.available(Mode.AUTO)).filter { it.address != current.address }
        val old = standby?.first
        if (old != null && pool.any { it.key == old.key } && reserve.alive() && reserve.verify()) return
        reserve.stop()
        standby = null
        val scores = Pings.previous(net)
        val node = ranked(net,pool,scores).firstOrNull() ?: pool.firstOrNull() ?: return
        val score = scores[node.address].takeUnless { node.udpOnly }
        if (reserve.start(net,node,null,score) && context.physical() == net) {
            standby = node to score
            deviceEvent("reserve","[АВТО] Резервный сервер проверен")
        } else reserve.stop()
    }

    private suspend fun runSession(request: Target) {
        var net = requireNotNull(request.network)
        var failedKey: String? = null
        var incident = false
        while (currentCoroutineContext().isActive && target.value == request) {
            if (context.physical() != net) {
                signal()
                delay(500)
                continue
            }
            val auto = fast
            val nodes = if (auto) eligible(net,Direct.available(Mode.AUTO)) else Direct.available(Mode.MANUAL)
            if (nodes.isEmpty()) { show(Stage.BLOCKED); delay(4000); continue }
            show(Stage.SELECTING)
            val backup = standby?.takeIf { (node,_) -> auto && Options.on("reserve") &&
                reserve.alive() && node.key != failedKey && nodes.any { it.key == node.key } }
            val recovered = backup != null && bringUp(request,net,backup.first,backup.second)
            dropReserve()
            val success = if (auto) recovered || pickFast(request,net,nodes,failedKey)
                else bringUp(request,net,nodes.single(),null)
            if (!success) {
                onCoreFailure()
                delay(restarts.failure())
                continue
            }
            val started = SystemClock.elapsedRealtime()
            if (incident && Recovery.level() != null) {
                Recovery.record(context,when {
                    recovered -> "Xray: подключён резервный сервер"
                    auto -> "Auto: туннель снова отвечает"
                    else -> "Direct: выбранный сервер снова отвечает"
                })
            }
            val silence = SilenceDetector()
            var sampleAt = started
            var idle = false
            var policy = Direct.autoPolicy.value
            var health = AutoHealth(policy,nextSwitch)
            var lastIo = runCatching { IoPoint.now() }.getOrNull()
            var earliest = started + AutoPolicy.CHECK_MS
            var nextCheck = started + (Recovery.level()?.period ?: AutoPolicy.CHECK_MS)
            while (currentCoroutineContext().isActive && core.alive()) {
                delay(minOf(1500L,(nextCheck - SystemClock.elapsedRealtime()).coerceAtLeast(200L)))
                signal()
                if (target.value != request) return
                val latest = liveNetwork
                if (latest != null && latest != net) {
                    net = latest
                    dropReserve()
                    health = AutoHealth(policy,nextSwitch)
                    nextCheck = maxOf(earliest,SystemClock.elapsedRealtime())
                }
                val saving = Options.saving(context)
                if (standby != null && (!fast || saving || !Options.on("reserve") ||
                        Direct.available(Mode.AUTO).none { it.key == standby?.first?.key })) dropReserve()
                if (fast && !saving && Options.on("reserve") && context.physical() == net)
                    Direct.status.value.node?.let { prepareReserve(net,it) }
                val now = SystemClock.elapsedRealtime()
                val level = Recovery.level()
                if (level != null && now >= sampleAt && !saving) {
                    sampleAt = now + 3000
                    val point = runCatching { IoPoint.now() }.getOrNull()
                    if (point != null) {
                        if (silence.observe(point,now,level.silence)) nextCheck = maxOf(earliest,now)
                        idle = point == lastIo
                        if (!idle) nextCheck = minOf(nextCheck,sampleAt + level.period)
                    }
                }
                if (now < nextCheck || now < earliest || context.physical() != net) continue
                val current = Direct.status.value.node ?: break
                if (policy != Direct.autoPolicy.value) {
                    policy = Direct.autoPolicy.value
                    health = AutoHealth(policy,nextSwitch)
                }
                val beforeProbe = runCatching { IoPoint.now() }.getOrNull()
                val online = core.verify()
                val ms = if (fast && online && !saving) Pings.sample(net,current)?.ms else null
                val completed = SystemClock.elapsedRealtime()
                earliest = completed + AutoPolicy.CHECK_MS
                nextCheck = completed + when {
                    !online -> AutoPolicy.CHECK_MS
                    saving || idle -> 30_000L
                    else -> (level?.period ?: if (fast) AutoPolicy.CHECK_MS else 30_000L)
                        .coerceIn(AutoPolicy.CHECK_MS,30_000L)
                }
                if (target.value != request || !core.alive()) break
                if (context.physical() != net) continue
                if (online) heartbeat(ms)
                if (fast && online && Options.on("rating")) history.success(net.networkHandle,current.key,ms)
                val io = runCatching { IoPoint.now() }.getOrNull()
                val defer = saving || Options.busy(context,lastIo,io)
                // A failed 204 endpoint alone cannot invalidate a busy data path.
                val flowing = largeTransfer(lastIo,beforeProbe) && (beforeProbe?.rx ?: 0) > (lastIo?.rx ?: 0)
                lastIo = io
                when (health.check(online || flowing,ms.takeUnless { defer || !fast },completed)) {
                    HealthAction.KEEP -> Unit
                    HealthAction.RECOVER -> {
                        deviceEvent("xray_health","[XRAY] Две последовательные проверки туннеля не прошли",true)
                        break
                    }
                    HealthAction.FIND_FASTER -> {
                        val candidate = faster(net,current,health,policy) ?: continue
                        currentCoroutineContext().ensureActive()
                        if (Options.busy(context,io,runCatching { IoPoint.now() }.getOrNull())) continue
                        if (!fast || target.value != request || context.physical() != net || Direct.autoPolicy.value != policy ||
                            Direct.available(Mode.AUTO).none { it.key == candidate.first.key }) continue
                        deviceEvent("xray_faster","[АВТО] Подтверждена замена: $ms → ${candidate.second.ms} мс")
                        dropReserve()
                        if (!bringUp(request,net,candidate.first,candidate.second)) {
                            if (!bringUp(request,net,current,null)) break
                        }
                        nextSwitch = SystemClock.elapsedRealtime() + AutoPolicy.COOLDOWN_MS
                        health = AutoHealth(policy,nextSwitch)
                        nextCheck = maxOf(earliest,SystemClock.elapsedRealtime()) + AutoPolicy.CHECK_MS
                    }
                }
            }
            failedKey = Direct.status.value.node?.key
            if (fast && failedKey != null) failure(net,failedKey)
            if (!core.alive()) deviceEvent("xray_exit","[XRAY] Процесс ядра завершился",true)
            onCoreFailure()
            incident = true
            delay(restarts.failure(SystemClock.elapsedRealtime() - started))
        }
    }

    /** Probe a bounded batch only after persistent slowdown. The live core keeps the TUN. */
    private suspend fun faster(net: Network, current: Node, health: AutoHealth,
                               policy: AutoPolicy): Pair<Node,Sample>? {
        val pool = eligible(net,Direct.available(Mode.AUTO)).filter { !it.udpOnly && it.address != current.address }
        if (pool.isEmpty()) return null
        val shortlist = if (pool.size <= 36) pool else
            (ordered(pool,Pings.previous(net)).take(12) + pool.shuffled().take(24)).distinctBy { it.key }
        val scores = Pings.scan(net,shortlist)
        for (node in ordered(shortlist,scores).take(3)) {
            val first = scores.getValue(node.address)
            if (first.ms > policy.targetMs || !core.alive() || policy != Direct.autoPolicy.value) break
            currentCoroutineContext().ensureActive()
            if (context.physical() != net) break
            if (!core.testCandidate(net,node,first)) continue
            val second = Pings.sample(net,node) ?: continue
            if (second.ip == first.ip && health.worthwhile(Pings.sample(net,current)?.ms,first.ms,second.ms))
                return node to second
        }
        return null
    }

    @Synchronized private fun heartbeat(ms: Int?) {
        if (closed || Direct.status.value.stage != Stage.ONLINE) return
        if (!heartbeatGate.allow(SystemClock.elapsedRealtime())) return
        if (fast) Direct.status.value = Direct.status.value.copy(delay = ms)
        val mode = if (fast) "AUTO" else "DIRECT"
        val volume = startBytes?.let { base -> runCatching { IoPoint.now().since(base) }.getOrNull() }
        val suffix = volume?.let { " · UID приложения: $it" } ?: ""
        // Coalesced as one rolling stats row; no extra traffic just for diagnostics.
        val ping = ms?.let { " · TCP $it мс" }.orEmpty()
        com.csqtt.client.TunnelManager.updateLog("session_xray_stats", "[$mode] Туннель проверен" + ping + suffix,25,
            level=com.csqtt.client.LogLevel.NET)
    }

    private suspend fun bringUp(request: Target, net: Network, node: Node, score: Sample?): Boolean {
        currentCoroutineContext().ensureActive()
        val mode = if (fast) Mode.AUTO else Mode.MANUAL
        if (target.value != request || context.physical() != net ||
            Direct.available(mode).none { it.key == node.key }) return false
        show(Stage.VERIFY,node,score?.ms)
        val fd = tun ?: return false
        val ok = core.start(net,node,fd,score,mtu)
        currentCoroutineContext().ensureActive()
        if (ok && context.physical() == net) {
            synchronized(this) {
                if (closed || target.value != request || request.version != version.get()) return false
                if (fast && (Options.on("rating") || Options.on("quarantine")))
                    history.success(net.networkHandle,node.key,score?.ms)
                show(Stage.ONLINE,node,score?.ms)
            }
            return true
        }
        core.stop()
        return false
    }

    private suspend fun pickFast(request: Target, net: Network, nodes: List<Node>, failedKey: String?): Boolean = coroutineScope {
        val head = if (nodes.size <= 64) nodes else {
            val recent = ordered(nodes,Pings.previous(net))
            (recent.take(12) + nodes.take(16) + nodes.shuffled().take(20)).distinctBy { it.address }
        }
        val sample = Pings.scan(net,head)
        val rest = if (nodes.size > 64) async {
            val tested = head.filterNot { it.udpOnly }.mapTo(hashSetOf()) { it.address }
            sample + Pings.scan(net,nodes.filterNot { it.address in tested })
        } else null
        val failed = hashSetOf<String>()
        suspend fun firstWorking(candidates: List<Node>, scores: Map<Endpoint,Sample>): Node? {
            for (node in candidates) {
                ensureActive()
                if (context.physical() != net) return null
                if (node.key in failed) continue
                if (bringUp(request,net,node,scores[node.address].takeUnless { node.udpOnly })) return node
                failure(net,node.key)
                failed.add(node.key)
            }
            return null
        }
        val order = ranked(net,head,sample).filterNot { it.key == failedKey }
        val early = firstWorking(order.take(if (rest == null) 64 else 3),sample)
        if (rest == null) return@coroutineScope early != null ||
            firstWorking(candidates(head,sample).filter { it.key == failedKey },sample) != null
        if (early != null) {
            // A second latency sample must not interrupt established TCP/UDP flows.
            rest.cancelAndJoin()
            return@coroutineScope true
        }
        val all = rest.await()
        firstWorking(ranked(net,nodes,all).sortedBy { it.key == failedKey },all) != null
    }

    @Synchronized fun finish(failed: Boolean = false, explicit: Boolean = true) {
        if (closed) return
        closed = true
        if (explicit) Direct.prefs.edit().putBoolean("active",false).apply()
        scope.cancel()
        runCatching { manager.unregisterNetworkCallback(callback) }
        core.shutdown()
        runCatching { tun?.close() }
        tun = null
        reserve.shutdown()
        Direct.status.value = Status(if (failed) Stage.FAILED else Stage.OFF)
        record(Direct.status.value.stage)
        if (!service.guarding) service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
    }
}
