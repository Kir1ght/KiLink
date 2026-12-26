package com.csqtt.client.direct

import android.net.Network
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal fun publicAddress(ip: InetAddress): Boolean {
    if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress ||
        ip.isAnyLocalAddress || ip.isMulticastAddress) return false
    val b = ip.address.map { it.toInt() and 255 }
    return if (b.size == 16) b[0] !in 252..253 else b[0] !in setOf(0,127) &&
        !(b[0] == 100 && b[1] in 64..127) && b[0] < 224
}

internal fun resolve(net: Network, host: String) = net.getAllByName(host)
    .filter(::publicAddress).sortedBy { it.address.size }.take(3)

internal data class Sample(val ms: Int, val ip: String)
internal data class Progress(val done: Int, val total: Int)
internal typealias Endpoint = Pair<String,Int>
internal fun ordered(nodes: List<Node>, scores: Map<Endpoint,Sample>): List<Node> =
    nodes.filter { !it.udpOnly && scores.containsKey(it.address) }.sortedBy { scores[it.address]?.ms }

// Hysteria has no TCP handshake to measure. Try it through the real core before declaring failure.
internal fun candidates(nodes: List<Node>, scores: Map<Endpoint,Sample>): List<Node> =
    ordered(nodes,scores) + nodes.filter { it.udpOnly }

internal object Pings {
    val progress = MutableStateFlow<Progress?>(null)
    val scores = MutableStateFlow<Map<Endpoint, Sample>>(emptyMap())
    private val lock = Mutex()
    @Volatile private var owner: Network? = null
    @Volatile private var manual: Job? = null
    private fun tcp(net: Network, endpoint: Endpoint): Sample? {
        val addresses = runCatching { resolve(net,endpoint.first) }.getOrNull() ?: return null
        for (addr in addresses) {
            try {
                net.socketFactory.createSocket().use { socket ->
                    val before = System.nanoTime()
                    socket.connect(InetSocketAddress(addr,endpoint.second),1700)
                    val elapsed = ((System.nanoTime()-before)/1_000_000L).coerceAtLeast(1).toInt()
                    return Sample(elapsed,requireNotNull(addr.hostAddress))
                }
            } catch (_: Exception) {}
        }
        return null
    }

    fun stopManual() { manual?.cancel() }
    fun measure(net: Network, nodes: List<Node>) {
        stopManual()
        manual = Direct.scope.launch { scan(net,nodes) }
    }

    fun previous(net: Network): Map<Endpoint, Sample> = if (owner == net) scores.value else emptyMap()

    fun sample(net: Network, node: Node): Sample? = if (node.udpOnly) null else tcp(net,node.address)

    suspend fun scan(net: Network,nodes: List<Node>): Map<Endpoint,Sample> = lock.withLock {
        val addresses = nodes.filterNot { it.udpOnly }.map { it.address }.distinct()
        val results = ConcurrentHashMap<Endpoint,Sample>()
        val next = AtomicInteger()
        val count = AtomicInteger()
        if (owner != net) scores.value = emptyMap()
        owner = net
        progress.value = Progress(0,addresses.size)
        try {
            coroutineScope {
                repeat(minOf(12,addresses.size)) {
                    launch(Dispatchers.IO) {
                        while (isActive) {
                            val entry = addresses.getOrNull(next.getAndIncrement()) ?: break
                            tcp(net,entry)?.let { results[entry] = it }
                            val done = count.incrementAndGet()
                            if (done % 8 == 0) progress.value = Progress(done,addresses.size)
                        }
                    }
                }
            }
            results.toMap().also {
                scores.value = (scores.value - addresses.toSet()) + it
                deviceEvent("probe","[ТЕСТ TCP] Ответили: ${it.size}/${addresses.size}")
            }
        } finally { progress.value = null }
    }
}

// Authenticate to a per-process loopback SOCKS endpoint. The health hostname is
// sent in domain form. There is deliberately no unproxied fallback or local DNS lookup.
internal fun tunnelCheck(login: ProbeLogin, host: String): Boolean = try {
    Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1",login.port),1000)
        socket.soTimeout = 4500
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        out.write(byteArrayOf(5,1,2))
        check(input.readUnsignedShort() == 0x0502)
        val secret = login.secret.toByteArray()
        out.write(byteArrayOf(1,5) + "probe".toByteArray() + byteArrayOf(secret.size.toByte()) + secret)
        check(input.readUnsignedShort() == 0x0100)
        val target = host.toByteArray()
        out.write(byteArrayOf(5,1,0,3,target.size.toByte()) + target + byteArrayOf(1,0xbb.toByte()))
        check(input.readUnsignedShort() == 0x0500)
        input.readByte()
        val size = when (input.readUnsignedByte()) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte()
            else -> error("Invalid address")
        }
        input.readFully(ByteArray(size+2))
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (factory.createSocket(socket,host,443,true) as SSLSocket).use { tls ->
            tls.soTimeout = 4500
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            tls.outputStream.write("GET /generate_204 HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
            val first = ByteArray(12)
            DataInputStream(tls.inputStream).readFully(first)
            String(first).matches(Regex("HTTP/1\\.[01] 20[04]"))
        }
    }
} catch (_: Exception) { false }
