package com.csqtt.client.direct

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val IP_HOST = "api.ipify.org"

// Keep the hostname unresolved on the device for the Xray request.
internal fun exitSocks(login: ProbeLogin, source: InputStream, out: OutputStream) {
    val input = DataInputStream(source)
    out.write(byteArrayOf(5, 1, 2))
    check(input.readUnsignedShort() == 0x0502)
    val secret = login.secret.toByteArray()
    require(secret.size in 1..255)
    out.write(byteArrayOf(1, 5) + "probe".toByteArray() + byteArrayOf(secret.size.toByte()) + secret)
    check(input.readUnsignedShort() == 0x0100)
    val host = IP_HOST.toByteArray()
    out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(1, 0xbb.toByte()))
    check(input.readUnsignedShort() == 0x0500 && input.readUnsignedByte() == 0)
    val size = when (input.readUnsignedByte()) {
        1 -> 4
        4 -> 16
        3 -> input.readUnsignedByte().also { check(it > 0) }
        else -> error("SOCKS address type")
    }
    input.readFully(ByteArray(size + 2))
}

// HTTP/1.0, identity, connection close. Never follow redirects or display arbitrary response text.
internal fun readExitIp(input: InputStream): String {
    val headers = StringBuilder()
    while (!headers.endsWith("\r\n\r\n")) {
        check(headers.length < 8192)
        headers.append(input.read().also { check(it >= 0) }.toChar())
    }
    val lines = headers.toString().split("\r\n")
    check(lines.first().matches(Regex("HTTP/1\\.[01] 200( .*)?")))
    var length: Int? = null
    for (line in lines.drop(1)) {
        when (line.substringBefore(':').trim().lowercase()) {
            "transfer-encoding", "content-encoding" -> error("Unexpected encoding")
            "content-length" -> {
                check(length == null)
                length = line.substringAfter(':').trim().toInt().also { check(it in 7..17) }
            }
        }
    }
    val body = StringBuilder()
    while (body.length < (length ?: 18)) {
        val next = input.read()
        if (next == -1) break
        body.append(next.toChar())
    }
    check(body.length <= 17 && (length == null || body.length == length))
    val ip = body.toString().removeSuffix("\n").removeSuffix("\r")
    val parts = ip.split('.')
    check(parts.size == 4)
    val bytes = parts.map { part ->
        val value = part.toInt()
        check(value in 0..255 && value.toString() == part)
        value.toByte()
    }.toByteArray()
    check(publicAddress(InetAddress.getByAddress(bytes)))
    return ip
}

private suspend fun requestIp(connect: (Socket) -> Unit): String = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        val socket = Socket(Proxy.NO_PROXY)
        continuation.invokeOnCancellation { runCatching { socket.close() } }
        continuation.resumeWith(runCatching {
            socket.use {
                socket.soTimeout = 5000
                check(continuation.isActive)
                connect(socket)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (factory.createSocket(socket, IP_HOST, 443, true) as SSLSocket).use { tls ->
                    tls.soTimeout = 5000
                    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    tls.startHandshake()
                    tls.outputStream.write(("GET / HTTP/1.0\r\nHost: $IP_HOST\r\n" +
                        "Accept-Encoding: identity\r\nConnection: close\r\n\r\n").toByteArray())
                    readExitIp(tls.inputStream.buffered())
                }
            }
        })
    }
}

internal suspend fun exitReport(tunnel: suspend () -> String, physical: (suspend () -> String)?): String {
    val exit = tunnel()
    val result = "Через Xray: $exit"
    if (physical == null) return result
    currentCoroutineContext().ensureActive()
    val direct = try {
        physical()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return "$result\nФизическая сеть недоступна для сравнения."
    }
    val comparison = if (direct == exit) "Адреса совпадают" else "Адреса различаются"
    return "$result\nФизическая сеть: $direct\n$comparison. Результат относится только к этим запросам."
}

internal suspend fun checkExitIp(context: Context, compare: Boolean): String? = withLiveProbe { login ->
    exitReport(tunnel = {
        requestIp { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", login.port), 1000)
            exitSocks(login, socket.inputStream, socket.outputStream)
        }
    }, physical = if (!compare) null else suspend {
        requestIp { socket ->
            val network = requireNotNull(context.physical())
            network.bindSocket(socket)
            val address = resolve(network, IP_HOST).first()
            socket.connect(InetSocketAddress(address, 443), 5000)
        }
    })
}

private enum class IpAction { ONCE, MONITOR, COMPARE }

@Composable
internal fun ExitIpPanel() {
    val context = LocalContext.current.applicationContext
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val status by Direct.status.collectAsState()
    val connected = status.stage == Stage.ONLINE
    var visible by remember { mutableStateOf(false) }
    val ready = visible && connected && lifecycle == Lifecycle.State.RESUMED
    var action by remember(ready, status.node) { mutableStateOf<IpAction?>(null) }
    var confirm by remember(ready, status.node) { mutableStateOf(false) }
    var report by remember(ready, status.node) { mutableStateOf("") }

    LaunchedEffect(ready, status.node, action) {
        val request = action ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        do {
            report = "Проверка…"
            val result = try {
                withTimeoutOrNull(20_000) { checkExitIp(context, request == IpAction.COMPARE) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            ensureActive()
            report = result ?: "Не удалось проверить IP. Проверьте подключение Xray."
            if (result == null || request != IpAction.MONITOR) {
                action = null
                break
            }
            delay(60_000)
        } while (isActive)
    }

    Column(Modifier.fillMaxWidth().onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
        .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Внешний IPv4", style = MaterialTheme.typography.titleMedium)
        Details("При проверке $IP_HOST увидит IP выхода Xray. Запрос идёт по HTTPS через локальный SOCKS. В режиме VK такого SOCKS нет, поэтому проверка недоступна.")
        if (!connected) {
            Details("Подключите Xray для проверки.")
        } else {
            if (report.isNotEmpty()) Text(report, style = MaterialTheme.typography.bodyMedium)
            if (action == null) {
                OutlinedButton(onClick = { action = IpAction.ONCE }, enabled = ready) { Text("Проверить IP") }
                Details("Мониторинг повторяет проверку через Xray каждую минуту, пока блок виден и соединение активно.")
                TextButton(onClick = { action = IpAction.MONITOR }, enabled = ready) { Text("Включить мониторинг") }
                TextButton(onClick = { confirm = true }, enabled = ready) { Text("Сравнить с физической сетью…") }
            } else {
                TextButton(onClick = { action = null; report = "" }) {
                    Text(if (action == IpAction.MONITOR) "Остановить мониторинг" else "Отменить")
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Раскрыть IP физической сети?") },
        text = { Text("После проверки Xray приложение один раз обратится к $IP_HOST по HTTPS в обход VPN через Wi-Fi или мобильную сеть. Сервис сможет связать оба IP. DNS-запрос также пройдёт через физическую сеть.") },
        confirmButton = { TextButton(onClick = { confirm = false; action = IpAction.COMPARE }) { Text("Сравнить один раз") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } }
    )
}
