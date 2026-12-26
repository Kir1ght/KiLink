package com.csqtt.client.direct

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A single-use, authenticated TCP dialer for one Xray server. */
internal class UplinkRelay(
    ctx: Context,
    private val preferred: Network,
    private val host: String,
    private val port: Int,
    private val dual: Boolean
) : Closeable {
    val password: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(24).also { SecureRandom().nextBytes(it) })
    private val context = ctx.applicationContext
    private val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val workers = ThreadPoolExecutor(0, 64, 15, TimeUnit.SECONDS, SynchronousQueue())
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val clients = mutableSetOf<Socket>()
    private data class Link(val network: Network, val client: Socket? = null)
    private val upstreams = mutableMapOf<Socket, Link>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val turn = AtomicInteger()
    private var listener: ServerSocket? = null
    @Volatile private var closed = false
    @Volatile private var verifiedIp: InetAddress? = null

    private val monitor = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            val lost = synchronized(this@UplinkRelay) {
                upstreams.filterValues { it.network == network }
                    .also { upstreams.keys.removeAll(it.keys) }
            }
            lost.forEach { (socket, link) ->
                socket.closeQuietly()
                // In-progress dials retain the client for fallback.
                link.client?.closeQuietly()
            }
        }
    }

    @Synchronized fun start(): Int {
        check(!closed && listener == null)
        require(host.isNotBlank() && port in 1..65535)
        try {
            val server = ServerSocket().also { listener = it }
            server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 16)
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            manager.registerNetworkCallback(request.build(), monitor)
            callbacks.add(monitor)
            if (dual) {
                val cell = object : ConnectivityManager.NetworkCallback() {}
                try {
                    manager.requestNetwork(request.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build(), cell)
                    callbacks.add(cell)
                } catch (_: RuntimeException) {
                    // Permission, policy or request quota: use already available networks.
                }
            }
            Thread({ accept(server) }, "KiLink-uplink").start()
            return server.localPort
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun accept(server: ServerSocket) {
        try {
            while (!closed) {
                val client = server.accept()
                val admitted = synchronized(this) { !closed && clients.size < 32 && clients.add(client) }
                if (!admitted) client.closeQuietly()
                else try {
                    workers.execute { serve(client) }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    release(client)
                }
            }
        } catch (_: IOException) {
            // Closing the listener wakes accept().
        } finally {
            close()
        }
    }

    private fun serve(client: Socket) {
        var remote: Socket? = null
        var pumping = false
        var deadline: ScheduledFuture<*>? = null
        try {
            deadline = timer.schedule({ client.closeQuietly() }, 5, TimeUnit.SECONDS)
            val output = client.getOutputStream()
            val target = uplinkHandshake(DataInputStream(client.getInputStream()), output, password, host, port)
                ?: return
            deadline.cancel(false)
            deadline = timer.schedule({ client.closeQuietly() }, 15, TimeUnit.SECONDS)
            val socket = dial(client, target.ip)
            remote = socket
            deadline.cancel(false)
            if (socket == null) {
                output.reply(4)
                return
            }
            output.reply(0)
            // Preserve TCP half-close, but bound the wait for the other end to finish.
            var halfClose: ScheduledFuture<*>? = null
            val lock = Any()
            fun pump(from: Socket, to: Socket) {
                try {
                    from.getInputStream().copyTo(to.getOutputStream(), 16384)
                    to.shutdownOutput()
                    synchronized(lock) {
                        if (halfClose == null && !client.isClosed) {
                            halfClose = timer.schedule({ release(client, socket) }, 60, TimeUnit.SECONDS)
                            return
                        }
                    }
                } catch (_: Exception) {
                    // A failed direction tears down the whole stream.
                }
                synchronized(lock) {
                    halfClose?.cancel(false)
                    release(client, socket)
                }
            }
            workers.execute { pump(client, socket) }
            pumping = true
            pump(socket, client)
        } catch (_: Exception) {
            // Malformed handshake, cancelled session or failed socket operation.
        } finally {
            deadline?.cancel(false)
            if (!pumping) release(client, remote)
        }
    }

    private fun routes(): List<Network> {
        val current = context.physical()
        val available = (listOfNotNull(current, preferred) + manager.allNetworks).distinct()
            .mapNotNull { net ->
                val caps = manager.getNetworkCapabilities(net) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
                net to caps
            }.sortedByDescending { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        val wifi = available.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }?.first
        val cell = available.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }?.first
        return uplinkOrder(available.map { it.first }, current, wifi, cell, dual, turn.getAndIncrement())
    }

    private fun dial(client: Socket, ip: InetAddress?): Socket? {
        val networks = routes()
        val answers = mutableMapOf<Network, List<InetAddress>>()
        fun addresses(net: Network) = answers.getOrPut(net) {
            if (closed || client.isClosed) emptyList() else try {
                resolve(net, host)
            } catch (_: IOException) { emptyList() }
        }
        // Xray may keep the original numeric address after DNS changes on handover.
        // It is only an identity check; never use a client-provided address to dial.
        if (!uplinkMatches(ip, verifiedIp) { candidate -> networks.any { candidate in addresses(it) } }) return null
        if (ip != null) verifiedIp = ip
        for (net in networks) for (address in addresses(net)) {
            if (closed || client.isClosed) return null
            val socket = try { net.socketFactory.createSocket() } catch (_: IOException) { continue }
            var connected = false
            try {
                synchronized(this) {
                    if (closed || client.isClosed) return null
                    upstreams[socket] = Link(net)
                }
                if (manager.getNetworkCapabilities(net) == null) continue
                socket.connect(InetSocketAddress(address, port), 2200)
                synchronized(this) {
                    if (closed || client.isClosed) return null
                    if (socket in upstreams) {
                        upstreams[socket] = Link(net, client)
                        connected = true
                        return socket
                    }
                }
            } catch (_: IOException) {
                // Try the next public address, then the next physical network.
            } finally {
                if (!connected) {
                    socket.closeQuietly()
                    synchronized(this) { upstreams.remove(socket) }
                }
            }
        }
        return null
    }

    private fun release(client: Socket, remote: Socket? = null) {
        client.closeQuietly()
        remote?.closeQuietly()
        synchronized(this) {
            clients.remove(client)
            if (remote != null) upstreams.remove(remote)
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        listener?.closeQuietly()
        clients.forEach { it.closeQuietly() }
        upstreams.keys.forEach { it.closeQuietly() }
        clients.clear()
        upstreams.clear()
        timer.shutdownNow()
        workers.shutdownNow()
        callbacks.forEach { runCatching { manager.unregisterNetworkCallback(it) } }
        callbacks.clear()
    }
}

private fun Closeable.closeQuietly() { runCatching { close() } }

internal fun <T : Any> uplinkOrder(
    available: List<T>, current: T?, wifi: T?, cell: T?, dual: Boolean, turn: Int
): List<T> {
    val first = if (dual && wifi != null && cell != null) {
        if (turn % 2 == 0) listOf(wifi, cell) else listOf(cell, wifi)
    } else listOfNotNull(current)
    return (first.filter { it in available } + available).distinct()
}

internal data class UplinkTarget(val ip: InetAddress?)

internal fun uplinkMatches(ip: InetAddress?, verified: InetAddress?, resolves: (InetAddress) -> Boolean): Boolean =
    ip == null || (publicAddress(ip) && (ip == verified || resolves(ip)))

private fun OutputStream.reply(status: Int) = write(byteArrayOf(5, status.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))

internal fun uplinkHandshake(
    input: DataInputStream, output: OutputStream, password: String, host: String, port: Int
): UplinkTarget? {
    fun bytes(size: Int = input.readUnsignedByte()) = ByteArray(size).also { input.readFully(it) }
    fun reject(code: Int): UplinkTarget? {
        output.reply(code)
        return null
    }
    if (input.readUnsignedByte() != 5) return null
    if (2.toByte() !in bytes()) {
        output.write(byteArrayOf(5, -1))
        return null
    }
    output.write(byteArrayOf(5, 2))
    if (input.readUnsignedByte() != 1 || !bytes().contentEquals("kilink".toByteArray()) ||
        !MessageDigest.isEqual(password.toByteArray(), bytes())) {
        output.write(byteArrayOf(1, 1))
        return null
    }
    output.write(byteArrayOf(1, 0))
    if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0)
        return reject(7)
    val ip = when (input.readUnsignedByte()) {
        1 -> InetAddress.getByAddress(bytes(4))
        4 -> InetAddress.getByAddress(bytes(16))
        3 -> {
            val domain = bytes().toString(Charsets.US_ASCII)
            if (!domain.removeSuffix(".").equals(host.removeSuffix("."), ignoreCase = true)) return reject(2)
            null
        }
        else -> return reject(8)
    }
    if (input.readUnsignedShort() != port || (ip != null && !publicAddress(ip))) return reject(2)
    return UplinkTarget(ip)
}
