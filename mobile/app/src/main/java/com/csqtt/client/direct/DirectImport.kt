package com.csqtt.client.direct

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.URLDecoder
import java.util.Base64

internal const val MAX_NODES = 10_000
internal const val MAX_BYTES = 8 * 1024 * 1024
internal data class ImportResult(val nodes: List<Node>, val skipped: Int)

internal fun String.trimFeed() = trim {
    it.isWhitespace() || it == '\uFEFF' || it == '\u200B' || it == '\u2060' || it == '\u200E' || it == '\u200F'
}

internal object DirectImport {
    private fun decode(text: String) = URLDecoder.decode(text.replace("+","%2B"),"UTF-8")
    private fun base64(text: String): String {
        val raw = text.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/')
        return String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
    }
    private fun options(query: String): Map<String,String> = query.replace("&amp;","&").split('&').associate {
        decode(it.substringBefore('=')).lowercase() to decode(it.substringAfter('=',""))
    }
    private fun params(net: String, security: String, p: Map<String,String>): JSONObject {
        val type = net.lowercase().ifEmpty { "tcp" }
        val sni = p["sni"].orEmpty().ifBlank { p["servername"].orEmpty() }.ifBlank { p["peer"].orEmpty() }
        val host = p["host"].orEmpty()
        val path = p["path"].orEmpty()
        val stream = obj("network" to type,"security" to security.lowercase())
        val alpn = p["alpn"]?.takeIf { it.isNotBlank() }?.split(',')?.map { it.trim() }?.let { JSONArray(it) }
        stream.put("tlsSettings", obj("serverName" to sni, "alpn" to alpn,"fingerprint" to (p["fp"] ?: p["fingerprint"])))
        stream.put("realitySettings",obj("serverName" to sni, "fingerprint" to p["fp"],
            "publicKey" to (p["pbk"] ?: p["publickey"] ?: p["password"]), "shortId" to (p["sid"] ?: p["shortid"]),
            "spiderX" to p["spx"], "mldsa65Verify" to p["pqv"]))
        val t = obj("path" to path, "host" to host)
        when (type) {
            "xhttp","splithttp" -> {
                p["extra"]?.takeIf { it.isNotBlank() }?.let {
                    val raw = if (it.startsWith("%")) decode(it) else it
                    checkDepth(raw)
                    t.put("extra", JSONObject(raw))
                }
                t.put("mode",p["mode"].orEmpty().ifBlank { "auto" })
                stream.put("xhttpSettings",t)
            }
            "ws","websocket" -> stream.put("wsSettings",t)
            "httpupgrade" -> stream.put("httpupgradeSettings",t)
            "grpc" -> stream.put("grpcSettings",obj("serviceName" to p["servicename"].orEmpty().ifBlank { path },
                "authority" to (p["authority"] ?: host),"multiMode" to (p["mode"] == "multi")))
            "tcp","raw" -> require(p["headertype"].orEmpty() in listOf("","none"))
        }
        return stream
    }

    private fun hysteria(title: String, endpoint: JSONObject, auth: String, sni: String): Node {
        val stream = obj("network" to "hysteria", "security" to "tls",
            "hysteriaSettings" to obj("version" to 2,"auth" to auth),
            "tlsSettings" to obj("serverName" to sni,"alpn" to JSONArray().put("h3")))
        return buildNode(title,"hysteria",endpoint.put("version",2),stream)
    }

    private fun websocketPlugin(plugin: String): JSONObject {
        val parts = plugin.split(';')
        require(parts.first() == "v2ray-plugin")
        val flags = parts.drop(1).associate { it.substringBefore('=') to it.substringAfter('=',"") }
        require(flags["mode"].orEmpty() in listOf("","websocket") && "mux" !in flags)
        val tls = "tls" in flags
        return params("ws", if (tls) "tls" else "none", flags + ("sni" to flags["host"].orEmpty()))
    }

    private fun link(raw: String, legacy: Boolean = false): Node {
        require(raw.length <= 65536 && "://" in raw)
        val scheme = raw.substringBefore("://").lowercase()
        val name = raw.substringAfter('#',"")
        val label = runCatching { decode(name) }.getOrDefault(name)
        val rest = raw.substringAfter("://").substringBefore('#')
        if (scheme == "vmess" && '@' !in rest.substringBefore('?')) {
            val text = base64(decode(rest.substringBefore('?'))).trimFeed()
            if (!text.startsWith("{")) {
                require(!legacy && '@' in text && ':' in text)
                val cipher = text.substringBefore(':')
                return link("vmess://${text.substringAfter(':')}?${rest.substringAfter('?',"")}&scy=$cipher#$name",true)
            }
            checkDepth(text)
            val j = JSONObject(text)
            return vmess(j,label)
        }
        require(scheme in setOf("vless","trojan","ss","vmess","hysteria2","hy2"))
        val p = options(rest.substringAfter('?',""))
        var pair = rest.substringBefore('?')
        if (scheme == "ss" && '@' !in pair) pair = base64(decode(pair))
        pair = pair.trimEnd('/')
        require('@' in pair)
        val identity = decode(pair.substringBeforeLast('@'))
        val address = pair.substringAfterLast('@')
        val hy = scheme == "hysteria2" || scheme == "hy2"
        val defaultPort = hy && (':' !in address || address.endsWith(']'))
        val host = if (defaultPort) address else address.substringBeforeLast(':')
        val port = if (defaultPort) 443 else address.substringAfterLast(':',"").toInt()
        val settings = obj("address" to host,"port" to port)
        if (hy) {
            require(p["obfs"].isNullOrEmpty() && p["mport"].isNullOrEmpty() && p["pinsha256"].isNullOrEmpty())
            return hysteria(label,settings,identity,p["sni"].orEmpty())
        }
        when (scheme) {
            "ss" -> {
                val decoded = if (':' in identity) identity else base64(identity)
                require(':' in decoded)
                settings.put("method", decoded.substringBefore(':')).put("password",decoded.substringAfter(':'))
                p["plugin"]?.takeIf(String::isNotEmpty)?.let {
                    return buildNode(label,"shadowsocks",settings,websocketPlugin(it))
                }
            }
            "trojan" -> settings.put("password",identity)
            else -> {
                settings.put("id",identity).put("flow",p["flow"]).put("encryption",p["encryption"])
                if (scheme == "vmess") settings.put("security",p["scy"] ?: p["encryption"])
            }
        }
        val sec = p["security"].orEmpty().ifEmpty {
            when {
                !p["pbk"].isNullOrBlank() || !p["publickey"].isNullOrBlank() -> "reality"
                scheme == "trojan" || p["tls"] in listOf("1","true","tls") -> "tls"
                else -> "none"
            }
        }
        return buildNode(label, if (scheme == "ss") "shadowsocks" else scheme,settings,
            params(p["type"] ?: p["network"] ?: p["net"] ?: p["obfs"] ?: "tcp",sec,p))
    }

    private fun vmess(j: JSONObject, fallback: String): Node {
        val flags = mapOf("host" to j.text("host"),"sni" to j.text("sni","host"),
            "path" to j.text("path"),"fp" to j.text("fp"),"alpn" to j.text("alpn"),
            "servicename" to j.text("serviceName"),"mode" to j.text("mode","type"))
        val tls = when (j.text("tls").lowercase()) {
            "true","1","tls" -> "tls"
            "false","0","" -> "none"
            else -> j.text("tls")
        }
        return buildNode(j.text("ps").ifEmpty { fallback },"vmess",
            obj("address" to j.text("add"),"port" to j.text("port").toInt(),"id" to j.text("id"),
                "security" to j.text("scy")),params(j.text("net"),tls,flags))
    }

    private fun xray(item: JSONObject, fallback: String, end: JSONObject, user: JSONObject): Node {
        val protocol = item.text("protocol").lowercase()
        return buildNode(item.text("remarks","name").ifBlank { fallback.ifBlank { item.text("tag") } },protocol,
            obj("address" to end.text("address"),"port" to end.getInt("port"),"id" to user.text("id"),
                "version" to end.opt("version"),
                "flow" to user.text("flow"),"encryption" to user.text("encryption"),"security" to user.text("security"),
                "password" to user.text("password"),"method" to user.text("method")),item.child("streamSettings"))
    }

    private fun proxy(item: JSONObject): Node {
        val proto = item.text("type").lowercase().ifBlank { if (item.has("method")) "ss" else "" }
        require(item.text("plugin","detour","dialer-proxy").isBlank())
        val tls = item.child("tls")
        val endpoint = obj("address" to item.text("server"),"port" to item.text("port","server_port").toInt())
        val sni = item.text("servername","sni").ifBlank { tls.text("server_name") }
        if (proto in listOf("hy2","hysteria2")) {
            require(item.text("obfs","ports","server_ports").isBlank())
            return hysteria(item.text("name","tag"),endpoint,item.text("password","auth"),sni)
        }
        val reality = item.optJSONObject("reality-opts") ?: tls.child("reality")
        val transport = item.child("transport")
        // sing-box's network is a TCP/UDP restriction; only transport.type describes encapsulation.
        val net = transport.text("type").ifBlank {
            if (item.has("server_port")) "tcp" else item.text("network").ifBlank { "tcp" }
        }.lowercase()
        val opt = item.optJSONObject("$net-opts") ?: transport
        val sec = when {
            item.has("reality-opts") || reality.optBoolean("enabled") -> "reality"
            item.optBoolean("tls") || tls.optBoolean("enabled") || proto == "trojan" -> "tls"
            else -> "none"
        }
        val headers = opt.child("headers")
        val flags = mapOf("host" to (headers.optJSONArray("Host")?.optString(0)
            ?: headers.text("Host","host").ifBlank { opt.text("host") }),
            "sni" to sni,
            "alpn" to ((item.optJSONArray("alpn") ?: tls.optJSONArray("alpn"))?.let { array ->
                (0 until array.length()).joinToString(",") { array.getString(it) }
            } ?: item.text("alpn")),
            "path" to opt.text("path"),"mode" to opt.text("mode"),
            "extra" to opt.text("extra"), "authority" to opt.text("authority"),
            "fp" to item.text("client-fingerprint").ifBlank { tls.child("utls").text("fingerprint") },
            "servicename" to opt.text("grpc-service-name","service_name"),
            "pbk" to reality.text("public-key","public_key"),"sid" to reality.text("short-id","short_id"))
        endpoint.put("id",item.text("uuid")).put("encryption",item.text("encryption")).put("flow",item.text("flow"))
            .put("method",item.text("cipher","method")).put("password",item.text("password"))
            .put("security",item.text("security","cipher"))
        return buildNode(item.text("name","tag","remarks"), if (proto == "ss") "shadowsocks" else proto,
            endpoint,params(net,sec,flags))
    }

    private fun checkDepth(input: String) {
        var depth = 0
        var string = false
        var escaped = false
        for (c in input) {
            if (escaped) { escaped = false; continue }
            if (string && c == '\\') { escaped = true; continue }
            if (c == '"') string = !string
            if (!string) when (c) {
                '[','{' -> require(++depth <= 32)
                ']', '}' -> require(--depth >= 0)
            }
        }
        require(depth == 0 && !string)
    }

    private val yaml = Regex("""(?m)^[ \t]*proxies[ \t]*:""")
    private val encodedUri = Regex("""(?i)^[a-z0-9]+%3a%2f%2f""")
    private val nodeUri = Regex("""(?i)^(vless|vmess|trojan|ss|hysteria2|hy2)://""")

    private fun unpack(input: String): String {
        var raw = input.trimFeed()
        repeat(3) {
            require(raw.isNotEmpty())
            if (raw.startsWith("[") || raw.startsWith("{") || yaml.containsMatchIn(raw) || raw.startsWith("- ")) return raw
            if (encodedUri.containsMatchIn(raw)) return raw
            if (raw.startsWith('"')) {
                raw = (JSONTokener(raw).nextValue() as String).trimFeed()
            } else {
                // Metadata lines can themselves contain URLs and precede Base64 data.
                if (raw.startsWith('#') || raw.startsWith(';') || raw.startsWith("//")) {
                    raw = raw.lineSequence().dropWhile {
                        val line = it.trimFeed()
                        line.isEmpty() || line.startsWith('#') || line.startsWith(';') || line.startsWith("//")
                    }.joinToString("\n").trimFeed()
                }
                if (raw.contains("://") || raw.startsWith("[") || raw.startsWith("{")) return raw
                // Distinguish a wrapped Base64 stream from independently encoded records, even without '='.
                if ('\n' in raw) {
                    val records = raw.lineSequence().filter { it.isNotBlank() }.take(2).toList()
                    if (records.size == 2 && records.all { record ->
                            runCatching { nodeUri.containsMatchIn(base64(record).trimFeed()) }.getOrDefault(false)
                        }) return raw
                }
                raw = try { base64(raw).trimFeed() } catch (_: IllegalArgumentException) { return raw }
            }
        }
        return raw
    }

    fun parse(input: String): ImportResult {
        require(input.length <= MAX_BYTES)
        val raw = unpack(input)
        val nodes = LinkedHashMap<String,Node>()
        var skipped = 0
        var attempts = 0
        fun accept(read: () -> Node) {
            require(++attempts <= 30000)
            val n = try { read() } catch (_: Exception) { skipped++; return }
            if (nodes.putIfAbsent(n.key,n) != null) skipped++
            require(nodes.size <= MAX_NODES)
        }
        fun line(input: String) {
            val text = input.trimFeed()
            if (text.isEmpty() || text.startsWith('#') || text.startsWith(';') || text.startsWith("//")) return
            accept {
                val uri = when {
                    encodedUri.containsMatchIn(text) -> decode(text)
                    "://" in text -> text
                    else -> base64(text).trimFeed()
                }
                link(uri)
            }
        }
        fun readJson(value: Any?, name: String = "", depth: Int = 0) {
            require(depth <= 32)
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) readJson(value.opt(i),name,depth+1)
                is JSONObject -> {
                    val list = value.optJSONArray("outbounds") ?: value.optJSONArray("proxies")
                        ?: value.optJSONArray("links") ?: value.optJSONArray("data") ?: value.optJSONArray("configs")
                        ?: value.optJSONArray("servers")
                    val label = value.text("remarks","name").ifBlank { name }
                    when {
                        list != null -> readJson(list,label,depth+1)
                        value.has("protocol") -> {
                            val settings = value.child("settings")
                            val servers = settings.optJSONArray("vnext") ?: settings.optJSONArray("servers")
                                ?: JSONArray().put(settings)
                            for (i in 0 until servers.length()) {
                                val server = servers.optJSONObject(i)
                                if (server == null) { skipped++; continue }
                                val users = server.optJSONArray("users") ?: JSONArray().put(server)
                                for (j in 0 until users.length()) accept {
                                    xray(value,label,server,users.getJSONObject(j))
                                }
                            }
                        }
                        value.has("add") && value.has("id") -> accept { vmess(value,label) }
                        !value.has("type") && value.has("data") -> readJson(value.opt("data"),label,depth+1)
                        !value.has("type") && value.has("link") -> readJson(value.opt("link"),label,depth+1)
                        else -> accept { proxy(value) }
                    }
                }
                is String -> {
                    val text = runCatching { unpack(value) }.getOrDefault(value)
                    if ((text.startsWith("[") || text.startsWith("{")) && depth < 8) {
                        val part = runCatching { checkDepth(text); JSONTokener(text).nextValue() }.getOrNull()
                        if (part != null) readJson(part,name,depth+1) else skipped++
                    } else text.lineSequence().forEach(::line)
                }
            }
        }
        when {
            raw.startsWith("[") || raw.startsWith("{") -> {
                checkDepth(raw)
                readJson(JSONTokener(raw).nextValue())
            }
            yaml.containsMatchIn(raw) || raw.startsWith("- ") -> {
                require(raw.length <= 3_000_000)
                val opt = LoaderOptions().apply {
                    maxAliasesForCollections = 0
                    nestingDepthLimit = 24
                    codePointLimit = 3_000_000
                    isAllowDuplicateKeys = false
                }
                val root = Yaml(SafeConstructor(opt)).load<Any>(raw)
                val items = (if (root is Map<*,*>) root["proxies"] else root) as List<*>
                for (item in items) accept { proxy(JSONObject(item as Map<*,*>)) }
            }
            else -> raw.lineSequence().forEach(::line)
        }
        require(nodes.isNotEmpty())
        return ImportResult(nodes.values.toList(),skipped)
    }
}
