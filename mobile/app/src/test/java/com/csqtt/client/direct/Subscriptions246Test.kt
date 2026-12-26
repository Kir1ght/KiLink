package com.csqtt.client.direct

import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Subscriptions246Test {
    private val id = "97305c7a-89c0-4b00-8673-604f63c64f54"
    private val edge = "edge.example"
    private val vless = "vless://$id@$edge:443?security=none"
    private val vmess = """{"v":"2","ps":"Demo","add":"$edge","port":"443","id":"$id","net":"tcp","tls":false}"""
    private val ss = "ss://${b64("aes-128-gcm:sample")}@$edge:443"
    private fun b64(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
    private fun parse(text: String) = DirectImport.parse(text).nodes.single()

    @Test fun urlWrappersOnlyAllowOneHttpsFeed() {
        val url = "https://sub.example/abc+d?x=3&y=cat%2B1"
        for (prefix in listOf("hiddify://import/","happ://add/","streisand://import/","v2raytun://import/")) {
            assertEquals(url,subscriptionLink("$prefix$url#Demo account"))
            assertThrows(FeedFailure::class.java) { subscriptionLink("${prefix}http://example.org/a") }
        }
        for (prefix in listOf("v2rayng","clash")) {
            assertEquals(url,subscriptionLink("$prefix://install-config?name=A&url=https%3A%2F%2Fsub.example%2Fabc%2Bd%3Fx%3D3%26y%3Dcat%252B1"))
        }
    }

    @Test fun mixedListsAndIndependentlyEncodedRows() {
        val second = vless.replace(edge,"example.org")
        val padded = vless.padEnd(vless.length + (3 - vless.length % 3) % 3, ' ')
        for (input in listOf("${b64(padded)}\n${b64(second)}", "$vless\n${b64(second)}",
            "$vless\n${second.replace("://","%3A%2F%2F")}", b64("$vless\n$second").chunked(57).joinToString("\n"))) {
            assertEquals(listOf(edge,"example.org"),DirectImport.parse(input).nodes.map { it.host })
        }
        val links = "$vless\n$ss\nmalformed\n$ss"
        assertEquals(2,DirectImport.parse(links).skipped)
    }

    @Test fun xrayExpandsValidEndpointsAndUsersAndIgnoresProviderRouting() {
        val feed = """{"outbounds":[{"protocol":"vless","settings":{"vnext":[
          {"address":"one.example","port":443,"users":[{"id":"$id"},{},{"id":"${id.dropLast(1)}5"}]},
          {"address":"two.example","port":443,"users":[{"id":"$id"}]}]},
          "streamSettings":{"network":"tcp","sockopt":{"interface":"private"}}}],
          "routing":{"domainStrategy":"private"}}"""
        val result = DirectImport.parse(JSONObject().put("data",b64(feed)).toString())
        assertEquals(listOf("one.example","one.example","two.example"),result.nodes.map { it.host })
        assertEquals(1,result.skipped)
        assertFalse(result.nodes.any { it.outbound.contains("private") })
    }

    @Test fun sip008AndYamlLists() {
        val data = """{"version":1,"servers":[{"server":"$edge","server_port":443,
            "method":"aes-128-gcm","password":"sample","plugin":"","remarks":"SIP008"}]}"""
        assertEquals(parse(ss).key,parse(data).key)
        assertEquals("SIP008",parse(data).title)
        val row = "- {name: demo, server: $edge, port: 443, type: vless, uuid: $id}"
        assertEquals(parse(vless).key,parse(row).key)
        assertEquals(parse(vless).key,parse("proxies:\n  $row").key)
    }

    @Test fun singBoxTransportAndHysteriaAliases() {
        val text = """{"outbounds":[{"type":"vmess","server":"$edge","server_port":8443,"uuid":"$id",
          "tls":{"enabled":true,"server_name":"sni.example","alpn":["h2","http/1.1"]},
          "transport":{"type":"ws","path":"/ws","headers":{"Host":["cdn.example"]}}}]}"""
        val stream = JSONObject(parse(text).outbound).child("streamSettings")
        assertEquals("cdn.example",stream.child("wsSettings").text("host"))
        assertEquals(2,stream.child("tlsSettings").getJSONArray("alpn").length())
        val hy = parse("hy2://p%2Bass@$edge/?sni=host.example")
        assertEquals(443,hy.port)
        assertEquals(hy.key,parse("hysteria2://p+ass@$edge:443?sni=host.example").key)
        assertEquals(hy.key,parse("""{"type":"hysteria2","server":"$edge","server_port":443,"password":"p+ass",
            "tls":{"enabled":true,"server_name":"host.example"}}""").key)
        assertEquals(listOf(hy),candidates(listOf(hy,parse(vless)),emptyMap()))
        assertThrows(IllegalArgumentException::class.java) { DirectImport.parse("hy2://pw@$edge:443?obfs=unknown") }
    }

    @Test fun exportSyntheticProfilesForOfflineCore() {
        val fixtures = mapOf(
            "vless" to vless,
            "vmess" to "vmess://${b64(vmess)}",
            "ss" to ss,
            "trojan" to "trojan://sample@$edge:443?sni=localhost",
            "hy2" to "hy2://sample@$edge:443/?sni=localhost",
            "vless-ws" to "$vless&type=ws&path=%2Fdemo",
            "vless-grpc" to "$vless&type=grpc&serviceName=tunnel",
            "vless-xhttp" to "$vless&type=xhttp&path=%2Fapi&mode=packet-up",
            "vless-upgrade" to "$vless&type=httpupgrade&path=%2Fapi",
            "ss-ws" to "$ss/?plugin=v2ray-plugin%3Bmode%3Dwebsocket%3Bhost%3Dcdn.example%3Bpath%3D%2Fws",
        )
        for ((key,link) in fixtures) {
            val node = parse(link)
            val config = xrayConfig(node,"127.0.0.1",ProbeLogin(39001,"fixture"),tun = false)
            assertEquals("proxy",JSONObject(config).first("outbounds").text("tag"))
            System.getenv("KILINK_TRAFFIC_QA")?.let { dir ->
                val folder = File(dir,"subscriptions").also { it.mkdirs() }
                File(folder,"$key.json").writeText(config)
                if (key == "vless") File(folder,"vless-uplink.json").writeText(
                    xrayConfig(node,"127.0.0.1",ProbeLogin(39001,"fixture"),tun = false,
                        uplink = ProbeLogin(39002,"fixture")))
            }
        }
        assertEquals(parse(vmess).key,parse("vmess://${b64("auto:$id@$edge:443")}").key)
    }
}
