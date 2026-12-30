package com.csqtt.client.direct

import android.net.Network
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Only the transport needs an address before a tunnel exists. Never consult DHCP DNS. */
internal object BootstrapDns {
    private data class Answer(val addresses: List<InetAddress>, val expires: Long)
    private val cache = mutableMapOf<Pair<Long,String>,Answer>()

    internal fun answers(body: String): List<InetAddress> {
        val result = JSONObject(body)
        require(result.optInt("Status",-1) == 0)
        val answers = result.optJSONArray("Answer") ?: return emptyList()
        return (0 until answers.length()).mapNotNull { i ->
            val row = answers.getJSONObject(i)
            if (row.optInt("type") != 1) return@mapNotNull null
            val ip = row.optString("data")
            if (LinkOptions.addresses(ip) != listOf(ip)) return@mapNotNull null
            InetAddress.getByName(ip).takeIf(::publicAddress)
        }.distinct().take(3)
    }

    fun resolve(network: Network, host: String): List<InetAddress> {
        if (':' in host || host.all { it.isDigit() || it == '.' }) {
            if (':' !in host && LinkOptions.addresses(host) != listOf(host)) return emptyList()
            return listOf(InetAddress.getByName(host)).filter(::publicAddress)
        }
        val name = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase()
        val key = network.networkHandle to name
        synchronized(cache) {
            cache[key]?.takeIf { it.expires > SystemClock.elapsedRealtime() }?.let { return it.addresses }
        }
        for (ip in listOf("1.1.1.1","1.0.0.1")) {
            val addresses = runCatching {
                val url = URL("https://$ip/dns-query?type=A&name=$name")
                val connection = network.openConnection(url,Proxy.NO_PROXY) as HttpsURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 2400
                    connection.readTimeout = 2400
                    connection.setRequestProperty("Accept","application/dns-json")
                    check(connection.responseCode == 200)
                    val bytes = ByteArray(32768)
                    var size = 0
                    connection.inputStream.use { input ->
                        while (size < bytes.size) {
                            val n = input.read(bytes,size,bytes.size - size)
                            if (n < 0) break
                            size += n
                        }
                    }
                    check(size < bytes.size)
                    answers(String(bytes,0,size,Charsets.UTF_8))
                } finally { connection.disconnect() }
            }.getOrNull()
            if (!addresses.isNullOrEmpty()) {
                synchronized(cache) {
                    if (cache.size >= 256) cache.clear()
                    cache[key] = Answer(addresses,SystemClock.elapsedRealtime() + 60_000)
                }
                return addresses
            }
        }
        return emptyList()
    }
}

internal object TunnelDns {
    fun config(preferred: List<String>, routes: JSONArray): JSONObject {
        val supported = LinkOptions.presets.values.flatMap { it.split(", ") }.toSet()
        val servers = (preferred.filter { it in supported } + listOf("1.1.1.1","8.8.8.8")).distinct()
        val secure = servers.map { "https://$it/dns-query" }
        val result = JSONArray()
        // The direct outbound may need a second lookup after sniffing Host/SNI.
        // Keep the first matching rule authoritative even on a DNS timeout.
        val decisions = (0 until routes.length()).map(routes::getJSONObject).filter {
            it.has("domain") && it.getString("outboundTag") != "block"
        }
        if (decisions.any { it.getString("outboundTag") == "direct" }) {
            for (route in decisions) {
                val group = if (route.getString("outboundTag") == "direct")
                    listOf("tcp+local://77.88.8.8:53") else secure
                for (url in group) result.put(obj("address" to url,"domains" to route.getJSONArray("domain"),
                    "skipFallback" to true,"finalQuery" to (url == group.last())))
            }
        }
        secure.forEach { result.put(it) }
        return obj("servers" to result,"disableFallbackIfMatch" to true,
            "tag" to "secure-dns","queryStrategy" to "UseIPv4")
    }

    /** Preserve rule order even for nested user exceptions in a preset suffix. */
    fun outbound(routes: JSONArray): JSONObject {
        val decisions = JSONArray().put(obj("action" to "return","qType" to 28,"rCode" to 0))
        for (i in 0 until routes.length()) {
            val route = routes.getJSONObject(i)
            val domains = route.optJSONArray("domain") ?: continue
            val action = when (route.getString("outboundTag")) {
                "block" -> "return"
                "direct" -> "direct"
                else -> "hijack"
            }
            decisions.put(obj("qType" to 1,"domain" to domains,"action" to action))
        }
        decisions.put(obj("action" to "hijack","qType" to 1))
        return obj("tag" to "resolver","protocol" to "dns","settings" to
            obj("rewriteAddress" to "77.88.8.8","rewritePort" to 53,"rules" to decisions))
    }
}
