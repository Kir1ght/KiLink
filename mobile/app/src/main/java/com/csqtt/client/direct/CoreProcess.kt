package com.csqtt.client.direct

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Network
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Volatile private var primaryLogin: ProbeLogin? = null

internal suspend fun withLiveProbe(check: suspend (ProbeLogin) -> String): String? {
    val login = primaryLogin ?: return null
    fun ready() = primaryLogin === login && Direct.status.value.stage == Stage.ONLINE
    if (!ready()) return null
    return check(login).takeIf { ready() }
}

// Standalone probes have no application traffic. Strict sessions still enforce
// explicit blocks; the profile removes all direct routes in that mode.
internal fun sessionRoutes(ctx: Context, hasTun: Boolean) =
    if (hasTun) TrafficProfile.read(ctx).also { check(!it.review) }.xrayRules(ctx, Direct.strict.value) else null

internal class CoreProcess(private val ctx: Context, private val primary: Boolean = false) {
    @Volatile private var relay: UplinkRelay? = null
    val mobile get() = relay != null && alive()
    // PR_SET_PDEATHSIG follows the creating thread on Linux. Keep that thread alive.
    private companion object {
        val launcher = Executors.newSingleThreadExecutor { Thread(it,"XrayLauncher") }.asCoroutineDispatcher()
    }
    private var child: Process? = null
    private var login: ProbeLogin? = null
    private var closed = false
    @Synchronized fun shutdown() { closed = true; stop() }

    @Synchronized fun stop() {
        if (primary && primaryLogin === login) primaryLogin = null
        runCatching { relay?.close() }
        relay = null
        child?.let { process ->
            if (closed) {
                runCatching { process.destroyForcibly() }.onFailure { runCatching { process.destroy() } }
            } else {
                runCatching { process.destroy() }
                runCatching { if (!process.waitFor(350,TimeUnit.MILLISECONDS)) process.destroyForcibly() }
            }
            runCatching { process.inputStream.close() }
            runCatching { process.outputStream.close() }
        }
        child = null
        login = null
    }

    @Synchronized private fun spawn(token: String, local: ProbeLogin): Process {
        check(!closed && child == null)
        val path = ctx.applicationInfo.nativeLibraryDir
        val bridge = File(path,"libxray_fd.so")
        val core = File(path,"libxray.so")
        check(bridge.canExecute() && core.canExecute())
        val builder = ProcessBuilder(bridge.path,core.path,token).redirectErrorStream(true)
        builder.environment()["XRAY_LOCATION_ASSET"] = RoutingAssets.dir(ctx).absolutePath
        builder.environment()["GOMEMLIMIT"] = "96MiB"
        builder.environment()["GOMAXPROCS"] = "3"
        return builder.start().also { process ->
            child = process
            login = local
            Direct.scope.launch {
                runCatching { process.inputStream.use { src ->
                    val buf = ByteArray(4096)
                    while (src.read(buf) != -1) {
                        // Drain the child pipe without retaining sensitive output.
                    }
                } }
            }
        }
    }

    @Synchronized fun alive() = child?.isAlive == true
    suspend fun verify(): Boolean {
        val local = synchronized(this) { login } ?: return false
        for (host in listOf("cp.cloudflare.com","www.gstatic.com")) {
            currentCoroutineContext().ensureActive()
            if (!alive()) return false
            if (tunnelCheck(local,host)) return true
        }
        return false
    }

    suspend fun testCandidate(net: Network, node: Node, score: Sample): Boolean {
        val probe = CoreProcess(ctx)
        return try {
            probe.start(net,node,null,score)
        } finally {
            probe.shutdown()
        }
    }

    @Synchronized private fun dialer(net: Network, node: Node): ProbeLogin {
        check(!closed)
        val bridge = UplinkRelay(ctx,net,node.host,node.port,Options.on("dual"))
        relay = bridge
        return ProbeLogin(bridge.start(),bridge.password)
    }

    suspend fun start(net: Network, node: Node, tun: ParcelFileDescriptor?, cached: Sample?,
                      mtu: Int = 1280): Boolean {
        stop()
        try {
            val ip = cached?.ip ?: resolve(net,node.host).firstOrNull()?.hostAddress ?: return false
            val downHost = JSONObject(node.outbound).child("streamSettings").child("xhttpSettings")
                .child("extra").child("downloadSettings").text("address")
            val downIp = if (downHost.isBlank()) null else resolve(net,downHost).firstOrNull()?.hostAddress ?: return false
            val local = ProbeLogin(ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { it.localPort },
                UUID.randomUUID().toString())
            val link = if (primary && tun != null && !node.udpOnly && downIp == null &&
                (Options.on("dual") || Options.on("handover"))) dialer(net,node) else null
            val routes = sessionRoutes(ctx, hasTun = tun != null)
            val config = xrayConfig(node,ip,local,tun != null,downIp,mtu,link,routes,LinkOptions.dns(emptyList()))
            val token = if (tun == null) "--probe" else "focsq-" + UUID.randomUUID()
            val process = withContext(launcher) { spawn(token,local) }
            if (tun != null) attach(process,token,tun)
            process.outputStream.use { it.write(config.toByteArray()) }
            for (attempt in 1..80) {
                if (!process.isAlive) return false
                delay(50)
                if (runCatching {
                        Socket().use { it.connect(InetSocketAddress("127.0.0.1",local.port),150) }
                    }.isSuccess) {
                    if (!verify()) return false
                    return synchronized(this) {
                        if (child !== process || !process.isAlive) false else {
                            if (primary) primaryLogin = local
                            true
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
        return false
    }

    private suspend fun attach(process: Process, token: String, tun: ParcelFileDescriptor) {
            val address = LocalSocketAddress(token,LocalSocketAddress.Namespace.ABSTRACT)
            var attached = false
            for (attempt in 1..60) {
                check(process.isAlive)
                val sock = LocalSocket()
                try {
                    sock.connect(address)
                } catch (_: Exception) {
                    sock.close()
                    delay(40)
                    continue
                }
                sock.use {
                    it.soTimeout = 2000
                    check(it.peerCredentials.uid == android.os.Process.myUid())
                    it.setFileDescriptorsForSend(arrayOf(tun.fileDescriptor))
                    it.outputStream.write('T'.code)
                    check(it.inputStream.read() == 'K'.code)
                    attached = true
                }
                break
            }
            check(attached)
    }
}
