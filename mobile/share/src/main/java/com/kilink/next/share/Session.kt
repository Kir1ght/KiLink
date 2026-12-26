package com.kilink.next.share

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock.elapsedRealtime
import java.io.Closeable
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("DEPRECATION")
internal fun candidates(cm: ConnectivityManager): List<Lan> {
    val upstream = cm.allNetworks.mapNotNull { cm.getLinkProperties(it)?.interfaceName }
    return NetworkInterface.getNetworkInterfaces().toList().flatMap { nic ->
        if (!nic.isUp || nic.isLoopback || nic.isPointToPoint || nic.name in upstream ||
            !nic.name.matches(Regex("(ap|softap|wlan|swlan|wifi|br|bridge)[a-zA-Z0-9_.-]*"))) emptyList()
        else nic.interfaceAddresses.mapNotNull {
            val ip = it.address as? Inet4Address ?: return@mapNotNull null
            val prefix = it.networkPrefixLength.toInt()
            if (ip.isSiteLocalAddress && prefix in 8..30) Lan(nic.name, ip, prefix) else null
        }
    }
}

private const val LIMIT = 12
private const val AUTHORITY = "com.kilink.next.sharestate"

internal class Session(
    private val context: Context, private val lan: Lan,
    private val started: (Int, String) -> Unit, private val stopped: () -> Unit
) : Closeable {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val closed = AtomicBoolean()
    private val workers = Executors.newFixedThreadPool(1 + LIMIT * 2)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val checks = Executors.newSingleThreadScheduledExecutor()
    private val slots = Semaphore(LIMIT)
    private val flows = ConcurrentHashMap.newKeySet<Flow>()
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var verified = elapsedRealtime()
    private lateinit var vpn: Network
    private lateinit var password: String

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { if (network == vpn) close() }
        override fun onAvailable(network: Network) { if (network != vpn) close() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == vpn && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) close()
        }
    }

    private fun active() = !closed.get() && cm.activeNetwork == vpn &&
        cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    // On Android 13+ a more specific exclusion can override the VPN default route.
    private fun LinkProperties.carries(ip: InetAddress): Boolean {
        val route = routes.filter { it.matches(ip) }.maxByOrNull { it.destination.prefixLength }
            ?: return false
        return Build.VERSION.SDK_INT < 33 || route.type == RouteInfo.RTN_UNICAST
    }

    private fun verify() {
        try {
            check(active() && lan in candidates(cm))
            val pm = context.packageManager
            val provider = pm.resolveContentProvider(AUTHORITY, 0)
            check(provider?.packageName == "com.kilink.next" &&
                pm.checkSignatures(context.packageName, "com.kilink.next") == PackageManager.SIGNATURE_MATCH)
            check(context.contentResolver.call(Uri.parse("content://$AUTHORITY"), "ready", null, null)
                ?.getBoolean("ready") == true && active())
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun start() {
        timer.scheduleWithFixedDelay({
            val now = elapsedRealtime()
            if (now - verified > 4000) close()
            flows.forEach { if (now >= it.deadline) it.close() }
        }, 250, 250, TimeUnit.MILLISECONDS)
        workers.execute {
            try {
                vpn = requireNotNull(cm.activeNetwork)
                verify()
                cm.registerDefaultNetworkCallback(callback)
                if (closed.get()) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                    return@execute
                }
                checks.scheduleWithFixedDelay({ verify(); verified = elapsedRealtime() }, 0, 750, TimeUnit.MILLISECONDS)
                password = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteArray(18).also { SecureRandom().nextBytes(it) })
                ServerSocket().use { server ->
                    listener = server
                    check(active())
                    server.bind(InetSocketAddress(lan.ip, 0), LIMIT)
                    started(server.localPort, password)
                    while (!closed.get()) {
                        val socket = server.accept()
                        if (!lan.accepts(socket.inetAddress) || socket.localAddress != lan.ip || !slots.tryAcquire()) {
                            socket.close()
                            continue
                        }
                        val flow = Flow(socket)
                        flows.add(flow)
                        if (closed.get()) flow.close() else workers.execute { flow.run() }
                    }
                }
            } catch (_: Exception) {
                // Never report addresses, credentials or platform exception messages.
            } finally { close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener?.close() }
        flows.forEach { it.close() }
        timer.shutdownNow()
        checks.shutdownNow()
        workers.shutdownNow()
        runCatching { cm.unregisterNetworkCallback(callback) }
        stopped()
    }

    private inner class Flow(private val client: Socket) : Closeable {
        @Volatile var deadline = elapsedRealtime() + 15_000
        @Volatile private var remote: Socket? = null

        fun run() {
            try {
                verify()
                client.soTimeout = 8000
                val socks = Socks(DataInputStream(client.getInputStream()), client.getOutputStream())
                if (!socks.authenticate(password)) return
                val target = try {
                    verify()
                    val destination = socks.destination { host ->
                        val link = requireNotNull(cm.getLinkProperties(vpn))
                        check(link.dnsServers.isNotEmpty() && link.dnsServers.all { link.carries(it) })
                        vpn.getAllByName(host)
                    }
                    verify()
                    check(cm.getLinkProperties(vpn)?.carries(destination.address) == true)
                    vpn.socketFactory.createSocket().also {
                        remote = it
                        check(!client.isClosed && active())
                        it.connect(destination, 8000)
                        val source = it.localAddress
                        check(cm.getLinkProperties(vpn)?.linkAddresses?.any { addr -> addr.address == source } == true)
                        verify()
                    }
                } catch (_: Exception) {
                    socks.reply(1)
                    return
                }
                client.soTimeout = 0
                deadline = elapsedRealtime() + 120_000
                socks.reply(0)
                workers.execute { relay(target, client) }
                relay(client, target)
            } catch (_: Exception) {
                // Protocol and connection failures terminate this client only.
            } finally {
                close()
                flows.remove(this)
                slots.release()
            }
        }

        private fun relay(from: Socket, to: Socket) {
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                val buffer = ByteArray(16384)
                while (!closed.get()) {
                    val count = input.read(buffer)
                    if (count < 0 || closed.get() || elapsedRealtime() - verified > 4000) break
                    output.write(buffer, 0, count)
                    deadline = elapsedRealtime() + 120_000
                }
            } catch (_: Exception) {
                // Closing either socket interrupts the opposite pump.
            } finally { close() }
        }

        override fun close() {
            runCatching { client.close() }
            runCatching { remote?.close() }
        }
    }
}
