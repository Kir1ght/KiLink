package com.csqtt.client.direct

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import org.json.JSONArray
import org.json.JSONObject

/** Portable policy. Only the user's additions travel; the two databases ship with KiLink. */
internal data class RuRouting(
    val ip: Boolean = true,
    val lan: Boolean = true,
    val proxy: String = "",
    val direct: String = "",
    val block: String = "",
) {
    val manual get() = ManualRoutes(block, proxy, direct)

    fun checked(active: Boolean = true): RuRouting {
        manual.checked(active)
        return this
    }

    fun portable(): JSONObject = JSONObject().put("format","kilink-ru-1").put("ip",ip)
        .put("lan",lan).put("block",block).put("proxy",proxy).put("direct",direct)

    fun vk() = manual.vk(preset = this)

    companion object {
        fun importDocument(text: String): RuRouting = JsonReader(StringReader(text)).use { reader ->
            val source = JSONObject()
            val seen = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(seen.add(key))
                when (key) {
                    "ip", "lan" -> source.put(key,reader.nextBoolean())
                    "format", "proxy", "direct", "block" -> {
                        require(reader.peek() == JsonToken.STRING)
                        source.put(key,reader.nextString())
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
            parse(source)
        }

        private fun list(source: JSONObject, key: String) =
            if (source.has(key)) requireNotNull(source.get(key) as? String) { "Ожидается список адресов: $key" } else ""

        fun parse(source: JSONObject, active: Boolean = true): RuRouting {
            require(source.get("format") == "kilink-ru-1")
            return RuRouting(source.get("ip") as Boolean,source.get("lan") as Boolean,
                list(source,"proxy"),list(source,"direct"),list(source,"block")).checked(active)
        }

    }
}

internal data class ManualRoutes(val block: String = "", val proxy: String = "", val direct: String = "") {
    val empty get() = block.isBlank() && proxy.isBlank() && direct.isBlank()

    // Empty lists are valid saved choices. The Xray obj() helper omits empty strings.
    fun stored(): JSONObject = JSONObject().put("block",block).put("proxy",proxy).put("direct",direct)

    private fun entries(text: String, title: String): List<String> =
        text.lineSequence().mapIndexedNotNull { i, raw ->
            val line = raw.trim()
            if (line.isEmpty()) null else try {
                entry(line)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("$title, строка ${i+1}: нужен домен, IP или сеть CIDR.")
            }
        }.distinct().toList()

    fun checked(active: Boolean, domainsOnly: Boolean = false) {
        require(block.length + proxy.length + direct.length <= 16384) { "Сократите списки до 16 384 символов." }
        if (!active) return
        val all = entries(block,"Блокировать") + entries(proxy,"Через VPN") + entries(direct,"Напрямую")
        require(all.size <= 512 && all.sumOf { it.length } <= 32768) {
            "Сократите списки до 512 записей и 32 КиБ."
        }
        require(!domainsOnly || all.all { it.startsWith("domain:") }) { "В этом списке допустимы только домены." }
    }

    fun vk(preset: RuRouting? = null, overlay: Boolean = false): String {
        fun ipv4(list: List<String>) = list.filterNot { it.startsWith("ip:") && ':' in it.substring(3) }
        val bypass = ipv4(entries(direct,"Напрямую")).toMutableList()
        if (preset != null) {
            bypass += "geosite:category-ru"
            if (preset.ip) bypass += "geoip:ru"
        }
        return obj("global" to true,"lan" to (preset?.lan == true),"proxy_dns" to true,"overlay" to overlay,
            "block" to JSONArray(ipv4(entries(block,"Блокировать"))),
            "proxy" to JSONArray(ipv4(entries(proxy,"Через VPN"))),"direct" to JSONArray(bypass)).toString()
    }

    fun xray(context: Context, preset: RuRouting?, strict: Boolean): JSONArray? {
        if (strict && block.isBlank() || empty && preset == null) return null
        val rules = JSONArray()
        fun add(tag: String, field: String, values: List<String>) {
            if (values.isNotEmpty()) rules.put(obj("type" to "field", "inboundTag" to JSONArray().put("apps"),
                "outboundTag" to tag, field to JSONArray(values)))
        }
        fun group(tag: String, lines: List<String>, ru: RuRouting? = null) {
            val domains = lines.filter { it.startsWith("domain:") }.toMutableList()
            val networks = lines.filter { it.startsWith("ip:") }.map { it.substring(3) }.toMutableList()
            if (ru != null) {
                domains += "geosite:category-ru"
                if (ru.ip) networks += "geoip:ru"
                if (ru.lan) networks += listOf("10.0.0.0/8","172.16.0.0/12","192.168.0.0/16","169.254.0.0/16")
            }
            add(tag,"domain",domains)
            add(tag,"ip",networks)
        }
        group("block",entries(block,"Блокировать"))
        if (!strict) {
            rules.put(obj("type" to "field","inboundTag" to JSONArray().put("apps"),
                "outboundTag" to "proxy","port" to "53"))
            group("proxy",entries(proxy,"Через VPN"))
            group("direct",entries(direct,"Напрямую"))
            if (preset != null) {
                RoutingAssets.prepare(context)
                add("proxy","domain",RoutingAssets.force)
                group("direct",emptyList(),preset)
            }
        }
        return rules
    }

    companion object {
        fun parse(source: JSONObject) = ManualRoutes(source.get("block") as String,
            source.get("proxy") as String, source.get("direct") as String)

        private fun entry(raw: String): String {
            require(raw.length <= 512 && '%' !in raw)
            if ('/' !in raw && ':' !in raw && !raw.all { it.isDigit() || it == '.' }) {
                val host = IDN.toASCII(raw.removePrefix("*.").removeSuffix("."), IDN.USE_STD3_ASCII_RULES).lowercase()
                require(host.length <= 253 && '.' in host && !host.endsWith('.') &&
                    host.substringAfterLast('.').any { it in 'a'..'z' })
                return "domain:$host"
            }
            val addr = raw.substringBefore('/')
            // Only numeric literals reach InetAddress. No DNS resolution while editing rules.
            if (':' in addr) require(addr.matches(Regex("[0-9A-Fa-f:]+")))
            else require(addr.split('.').let { parts -> parts.size == 4 && parts.all {
                it.toIntOrNull() in 0..255 && it.toInt().toString() == it
            } })
            val parsed = try { InetAddress.getByName(addr) } catch (_: java.net.UnknownHostException) {
                throw IllegalArgumentException()
            }
            require((':' in addr) == (parsed is Inet6Address))
            val bytes = parsed.address
            val size = bytes.size * 8
            val bits = if ('/' in raw) raw.substringAfter('/').toInt() else size
            require('/' !in raw || raw.substringAfter('/') == bits.toString())
            require(bits in 0..size && (bits until size).none {
                bytes[it/8].toInt() and (128 shr (it%8)) != 0
            })
            return "ip:$addr/$bits"
        }
    }
}

internal object RoutingAssets {
    val force = listOf("google","youtube","meta","twitter","discord","openai","anthropic",
        "github","netflix","spotify","twitch","cloudflare","russia-blocked","international").map { "geosite:$it" }

    fun dir(context: Context) = java.io.File(context.noBackupFilesDir,"routing-${com.csqtt.client.BuildConfig.VERSION_CODE}")

    // Install each bundled asset once, never expose a partial file to the child.
    @Synchronized fun prepare(context: Context) {
        val directory = dir(context)
        check(directory.isDirectory || directory.mkdirs())
        for (name in listOf("geosite.dat","geoip.dat")) {
            val dest = java.io.File(directory,name)
            if (dest.isFile && dest.length() > 0) continue
            val temp = java.io.File(directory,"$name.tmp")
            try {
                context.assets.open("geosite/$name").use { input ->
                    temp.outputStream().use { out -> check(input.copyTo(out) > 0) }
                }
                check(temp.renameTo(dest))
            } finally { temp.delete() }
        }
    }
}
