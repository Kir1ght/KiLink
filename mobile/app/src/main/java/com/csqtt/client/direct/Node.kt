package com.csqtt.client.direct

import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.security.MessageDigest
import java.util.Base64

internal fun obj(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().also { out ->
    for ((k,v) in pairs) if (v != null && v != "") out.put(k,v)
}
internal fun JSONObject.text(vararg names: String): String {
    for (name in names) if (!isNull(name)) {
        val value = optString(name, "").trim()
        if (value.isNotEmpty()) return value
    }
    return ""
}
internal fun JSONObject.child(name: String) = optJSONObject(name) ?: JSONObject()
internal fun JSONObject.first(name: String) = optJSONArray(name)?.optJSONObject(0) ?: JSONObject()
internal fun stableKey(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).copyOf(18)
)

internal fun String.displayName() = take(120).filterNot {
    it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}.trim()

internal data class Node(
    val title: String, val host: String, val port: Int, val protocol: String,
    val transport: String, val security: String, val outbound: String,
) {
    val key = stableKey(outbound)
    val address get() = host to port
    val udpOnly get() = transport == "hysteria"
    val summary get() = listOf(protocol, transport, security).filter { it != "none" }.joinToString(" · ").uppercase()
    override fun toString() = "Node($protocol, $transport)"
}

internal fun cleanHost(value: String): String {
    val host = value.trim().removeSurrounding("[", "]")
    require(host.isNotEmpty() && host.length <= 253)
    if (':' in host) {
        require(host.matches(Regex("[a-fA-F0-9:.]{2,45}")))
        return host.lowercase()
    }
    return IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase().also {
        require(it != "localhost" && !it.endsWith(".local") && '.' in it)
    }
}

private fun JSONObject.pick(vararg fields: String): JSONObject = JSONObject().also { out ->
    for (key in fields) if (has(key) && !isNull(key)) out.put(key, get(key))
}

// Only recognized transport options enter the core. Never load a provider's
// routing, log locations, system settings, extra listeners or direct outbounds.
private fun safeStream(src: JSONObject, address: String, nested: Boolean = false): JSONObject {
    val net = when (val type = src.text("network").lowercase()) {
        "", "tcp", "raw" -> "tcp"
        "splithttp", "xhttp" -> "xhttp"
        "ws", "websocket" -> "ws"
        "httpupgrade", "grpc", "hysteria" -> type
        else -> error("Transport")
    }
    val sec = src.text("security").lowercase().ifEmpty { "none" }
    val result = obj("network" to net, "security" to sec)
    if (nested) {
        if (src.has("address")) result.put("address", cleanHost(src.text("address")))
        if (src.has("port")) result.put("port", src.getInt("port").also { require(it in 1..65535) })
    }
    when (sec) {
        "reality" -> {
            require(net in listOf("tcp","xhttp","grpc"))
            val r = src.child("realitySettings")
            val pk = r.text("publicKey","password").trimEnd('=')
            require(pk.length == 43 && Base64.getUrlDecoder().decode(pk).size == 32)
            val sid = r.text("shortId")
            require(sid.length % 2 == 0 && sid.matches(Regex("[0-9a-fA-F]{0,16}")))
            result.put("realitySettings", obj(
                "serverName" to r.text("serverName").ifBlank { address },
                "fingerprint" to r.text("fingerprint").ifBlank { "chrome" },
                "password" to pk, "spiderX" to r.text("spiderX").ifBlank { "/" },
                "mldsa65Verify" to r.text("mldsa65Verify")
            ).put("shortId",sid))
        }
        "tls" -> {
            val t = src.child("tlsSettings")
            val tls = t.pick("alpn","fingerprint","pinnedPeerCertSha256","echConfigList")
            tls.put("serverName", t.text("serverName").ifBlank { address })
            result.put("tlsSettings", tls)
        }
        "none" -> Unit
        else -> error("Security")
    }
    when (net) {
        "hysteria" -> {
            require(sec == "tls" && !nested)
            val hy = src.child("hysteriaSettings")
            require(hy.getInt("version") == 2 && hy.getString("auth").isNotEmpty())
            result.put("hysteriaSettings", hy.pick("version","auth"))
        }
        "xhttp" -> {
            val x = src.optJSONObject("xhttpSettings") ?: src.child("splithttpSettings")
            val mode = x.text("mode").ifEmpty { "auto" }
            require(mode in setOf("auto","packet-up","stream-up","stream-one"))
            val conf = obj("mode" to mode, "host" to x.text("host"), "path" to x.text("path").ifEmpty { "/" })
            val extra = x.optJSONObject("extra") ?: x
            val allowed = extra.pick("headers","xPaddingBytes","xPaddingObfsMode","xPaddingKey","xPaddingHeader",
                "xPaddingPlacement","xPaddingMethod","uplinkHTTPMethod","sessionIDPlacement","sessionIDKey",
                "sessionIDTable","sessionIDLength","seqPlacement","seqKey","uplinkDataPlacement","uplinkDataKey",
                "uplinkChunkSize","noGRPCHeader","noSSEHeader","scMaxEachPostBytes","scMinPostsIntervalMs",
                "scMaxBufferedPosts","scStreamUpServerSecs","xmux","h2Params")
            extra.optJSONObject("downloadSettings")?.let { download ->
                require(!nested)
                allowed.put("downloadSettings",safeStream(download,download.text("address").ifBlank { address },true))
            }
            if (allowed.length() > 0) conf.put("extra", allowed)
            result.put("xhttpSettings",conf)
        }
        "ws","httpupgrade" -> {
            val key = if (net == "ws") "wsSettings" else "httpupgradeSettings"
            val opt = src.child(key).pick("host","path","headers")
            if (opt.text("host").isBlank() && opt.child("headers").text("Host","host").isEmpty() && sec == "none") {
                opt.put("host",address)
            }
            result.put(key,opt)
        }
        "grpc" -> result.put("grpcSettings",src.child("grpcSettings").pick("authority","serviceName","multiMode","user_agent"))
        "tcp" -> {
            val raw = src.optJSONObject("rawSettings") ?: src.child("tcpSettings")
            require(raw.child("header").text("type") in listOf("","none"))
        }
    }
    return result
}

internal fun buildNode(title: String, protocol: String, settings: JSONObject, stream: JSONObject): Node {
    val host = cleanHost(settings.text("address"))
    val port = settings.getInt("port").also { require(it in 1..65535) }
    val user = obj("address" to host,"port" to port)
    when (protocol) {
        "hysteria" -> {
            require(settings.getInt("version") == 2)
            user.put("version",2)
        }
        "vless","vmess" -> {
            val id = settings.text("id")
            require(id.isNotBlank() && id.length <= 64 && id.none(Char::isISOControl))
            user.put("id",id)
            if (protocol == "vless") {
                user.put("encryption",settings.text("encryption").ifEmpty { "none" })
                if (settings.text("flow").isNotEmpty()) user.put("flow",settings.text("flow"))
            } else user.put("security",settings.text("security").ifBlank { "auto" })
        }
        "trojan","shadowsocks" -> {
            val pass = settings.getString("password")
            require(pass.isNotEmpty())
            user.put("password",pass)
            if (protocol == "shadowsocks") user.put("method",settings.getString("method"))
        }
        else -> error("Protocol")
    }
    val safe = safeStream(stream,host)
    require((protocol == "hysteria") == (safe.text("network") == "hysteria"))
    val outbound = obj("tag" to "proxy","protocol" to protocol,"settings" to user,"streamSettings" to safe).toString()
    require(outbound.length < 65_536)
    return Node(title.displayName().ifBlank { "$host:$port" },host,port,protocol,safe.getString("network"),
        safe.getString("security"),outbound)
}

internal data class ProbeLogin(val port: Int, val secret: String) {
    override fun toString() = "ProbeLogin"
}

internal fun xrayConfig(node: Node, ip: String, login: ProbeLogin, tun: Boolean = true, downIp: String? = null,
                        mtu: Int = 1280, uplink: ProbeLogin? = null, routes: JSONArray? = null,
                        resolvers: List<String> = emptyList()): String {
    val outbound = JSONObject(node.outbound)
    outbound.getJSONObject("settings").put("address",ip)
    if (downIp != null) outbound.getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        .getJSONObject("extra").getJSONObject("downloadSettings").put("address",downIp)
    val incoming = JSONArray()
    val appTun = obj("protocol" to "tun","settings" to obj("name" to "tun0","mtu" to mtu.coerceIn(1280,1360)))
    if (tun) incoming.put(appTun)
    incoming.put(obj("protocol" to "socks","listen" to "127.0.0.1","port" to login.port,
        "settings" to obj("auth" to "password","udp" to false,
            "accounts" to JSONArray().put(obj("user" to "probe","pass" to login.secret)))))
    val outgoing = JSONArray().put(outbound)
    if (uplink != null) {
        val stream = outbound.child("streamSettings")
        stream.put("sockopt", stream.child("sockopt").put("dialerProxy","uplink"))
        outbound.put("streamSettings",stream)
        outgoing.put(obj("protocol" to "socks","tag" to "uplink","settings" to obj(
            "address" to "127.0.0.1","port" to uplink.port,"user" to "kilink","pass" to uplink.secret)))
    }
    val config = obj("log" to obj("loglevel" to "none"),"inbounds" to incoming, "outbounds" to outgoing)
    if (tun) {
        // No trusted capability signal for IPv6 from subscription nodes. Capture
        // both families and fail closed until the upstream is known to carry IPv6.
        val guarded = JSONArray()
        fun guard(field: String, value: Any, tag: String) {
            guarded.put(obj("type" to "field","inboundTag" to JSONArray().put("apps"),
                field to value,"outboundTag" to tag))
        }
        guard("port","853","block")
        guard("ip", JSONArray().put("::/0"),"block")
        guarded.put(obj("type" to "field","inboundTag" to JSONArray().put("apps"),
            "network" to "udp","port" to "443","outboundTag" to "block"))
        var dnsAdded = false
        var keepIp = false
        if (routes != null) for (i in 0 until routes.length()) {
            val rule = routes.getJSONObject(i)
            if (rule.has("ip") && !rule.getJSONArray("ip").let { ips ->
                    (0 until ips.length()).all { ips.getString(it) in setOf("geoip:ru","10.0.0.0/8",
                        "172.16.0.0/12","192.168.0.0/16","169.254.0.0/16") }
                }) keepIp = true
            if (!dnsAdded && rule.getString("outboundTag") != "block") {
                guard("port","53","resolver")
                dnsAdded = true
            }
            if (rule.optString("port") != "53") guarded.put(rule)
        }
        if (!dnsAdded) guard("port","53","resolver")
        guarded.put(obj("type" to "field","inboundTag" to JSONArray().put("secure-dns"),"outboundTag" to "proxy"))
        config.put("dns",TunnelDns.config(resolvers,guarded))
        outgoing.put(TunnelDns.outbound(guarded))
        val rules = guarded
        appTun.put("tag","apps").put("sniffing",obj("enabled" to true,"routeOnly" to keepIp,
            "destOverride" to JSONArray(listOf("http","tls"))))
        val destinations = (0 until rules.length()).map { rules.getJSONObject(it).getString("outboundTag") }
        if ("direct" in destinations) outgoing.put(obj("protocol" to "freedom","tag" to "direct",
            "settings" to obj("domainStrategy" to "ForceIPv4")))
        if ("block" in destinations) outgoing.put(obj("protocol" to "blackhole","tag" to "block","settings" to JSONObject()))
        config.put("routing",obj("domainStrategy" to "AsIs","rules" to rules))
    }
    return config.toString()
}
