package com.kilink.next.share

import android.app.Activity
import android.content.pm.PackageManager
import android.net.*
import android.os.Build
import android.os.Bundle
import android.widget.*
import java.net.*
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

internal fun numericIp(raw: String, ipv6: Boolean): String {
    require(raw.length in 2..45 && raw.all { it in "0123456789abcdefABCDEF:." })
    require(if (ipv6) ':' in raw else raw.matches(Regex("""(\d+\.){3}\d+""")))
    val ip = InetAddress.getByName(raw)
    require((ip is Inet6Address) == ipv6 && !ip.isLoopbackAddress && !ip.isAnyLocalAddress &&
        !ip.isSiteLocalAddress && !ip.isLinkLocalAddress && !ip.isMulticastAddress)
    if (ipv6) {
        val (a,b,c,d) = ip.address.map { it.toInt() and 255 }
        require(a and 0xe0 == 0x20 && !(a == 32 && b == 1 && c == 13 && d == 184))
    } else require(publicIp(ip))
    return requireNotNull(ip.hostAddress)
}

class LeakActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48,96,48,48)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(body) })
        fun label(value: String, size: Float) = TextView(this).apply {
            text = value
            textSize = size
            setPadding(0,16,0,16)
            body.addView(this)
        }
        label("KiLink · Проверка утечек",22f)
        label("Проверяется маршрут KiLink Share. Запросы к api.ipify.org и api6.ipify.org отправляются через VPN. Сервисы увидят IP выхода. Для проверки DNS используется имя example.org.",16f)
        val result = label("",17f)
        body.addView(Button(this).apply {
            text = "Проверить"
            setOnClickListener {
                isEnabled = false
                result.text = "Проверка…"
                worker.execute {
                    val report = runCatching { inspect() }.getOrElse {
                        "VPN KiLink недоступен для Share или сеть изменилась. Проверьте подключение и исключения. Результат не подтверждён."
                    }
                    runOnUiThread { result.text = report; isEnabled = true }
                }
            }
        })
        label("Сравните IPv4 с выходом в KiLink. Разные адреса требуют проверки: сервер может иметь несколько выходов. Проверка маршрута DNS не устанавливает, какой резолвер получил запрос. Ошибка IPv6 не доказывает его блокировку.",15f)
    }

    private fun inspect(): String {
        val cm = requireNotNull(getSystemService(ConnectivityManager::class.java))
        val vpn = requireNotNull(cm.activeNetwork)
        fun guard() {
            check(!Thread.currentThread().isInterrupted && cm.activeNetwork == vpn &&
                cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            check(packageManager.checkSignatures(packageName,"com.kilink.next") == PackageManager.SIGNATURE_MATCH)
            check(contentResolver.call(Uri.parse("content://com.kilink.next.sharestate"),"diagnose",null,null)
                ?.getBoolean("ready") == true)
        }
        guard()
        val link = requireNotNull(cm.getLinkProperties(vpn))
        fun routed(ip: InetAddress): Boolean {
            val route = link.routes.filter { it.matches(ip) }.maxByOrNull { it.destination.prefixLength } ?: return false
            return Build.VERSION.SDK_INT < 33 || route.type == RouteInfo.RTN_UNICAST
        }
        fun exit(host: String, v6: Boolean): String {
            guard()
            return runCatching {
                val addresses = vpn.getAllByName(host)
                check(addresses.isNotEmpty() && addresses.all { routed(it) && (it is Inet6Address) == v6 })
                val conn = vpn.openConnection(URL("https://$host/"),java.net.Proxy.NO_PROXY) as HttpsURLConnection
                try {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    check(conn.responseCode == 200)
                    val value = conn.inputStream.bufferedReader().use { input ->
                        buildString {
                            while (length < 48) {
                                val c = input.read()
                                if (c < 0) break
                                append(c.toChar())
                            }
                        }
                    }
                    numericIp(value.trim(),v6)
                } finally { conn.disconnect() }
            }.getOrDefault("не удалось подтвердить")
        }
        val dns = when {
            link.dnsServers.isEmpty() -> "нет данных"
            !link.dnsServers.all(::routed) -> "внимание: маршрут к DNS вне VPN"
            runCatching { vpn.getAllByName("example.org").isNotEmpty() }.getOrDefault(false) ->
                "адреса DNS охвачены VPN, имя разрешено"
            else -> "нет ответа"
        }
        val v4 = exit("api.ipify.org",false)
        val v6 = exit("api6.ipify.org",true)
        guard()
        check(link == cm.getLinkProperties(vpn))
        return "Маршрут KiLink Share: VPN\nIPv4: $v4\nIPv6: $v6\nDNS: $dns"
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
