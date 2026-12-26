package com.csqtt.client.direct

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.Base64

class DirectImportTest {
    private val id = "97305c7a-89c0-4b00-8673-604f63c64f54"
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it+10).toByte() })
    private val xhttp = "vless://$id@edge.example:443?security=reality&type=xhttp&pbk=$key&sid=03ab" +
        "&sni=host.example&fp=chrome&mode=packet-up&path=%2Fstream%3Fv%3D1&spx=%2F" +
        "&extra=%7B%22xPaddingBytes%22%3A%22100-800%22%7D#North%20One"
    private val basic = "vless://$id@one.example:443?type=tcp&security=tls&sni=front.example"
    private fun b64(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())

    @Test fun xhttpRealityKeepsParametersAndEncodesFlatSettings() {
        val n = DirectImport.parse(xhttp).nodes.single()
        assertEquals("North One",n.title)
        val out = JSONObject(n.outbound)
        assertFalse(out.child("settings").has("vnext"))
        assertEquals(id,out.child("settings").text("id"))
        val s = out.child("streamSettings")
        assertEquals(key,s.child("realitySettings").text("password"))
        assertEquals("03ab",s.child("realitySettings").text("shortId"))
        assertEquals("/stream?v=1",s.child("xhttpSettings").text("path"))
        assertEquals("100-800",s.child("xhttpSettings").child("extra").text("xPaddingBytes"))
        assertFalse(n.toString().contains(id))
    }

    @Test fun tenThousandVlessNodesAndDuplicates() {
        val text = (1..10000).joinToString("\n") { "vless://$id@e$it.example:443?security=tls#Edge-$it" }
        val parsed = DirectImport.parse(b64(text+"\n"+text.substringBefore('\n')+"\ninvalid"))
        assertEquals(10000,parsed.nodes.size)
        assertEquals(2,parsed.skipped)
        assertEquals("Edge-10000",parsed.nodes.last().title)
    }

    @Test fun uriListAndUrlSafeBase64() {
        val tok = Base64.getUrlEncoder().withoutPadding().encodeToString((xhttp+"\n"+basic).toByteArray())
        assertEquals(2,DirectImport.parse(tok.chunked(64).joinToString("\n")).nodes.size)
    }

    @Test fun xrayJsonRebuildsFromProxyOnly() {
        val data = """[{"remarks":"A","inbounds":[{"port":1234}],"outbounds":[
            {"protocol":"vless","settings":{"vnext":[{"address":"e.example","port":443,
            "users":[{"id":"$id","encryption":"none"}]}]},
            "streamSettings":{"network":"xhttp","security":"reality","realitySettings":{
            "publicKey":"$key","serverName":"server.example","masterKeyLog":"/private"},
            "sockopt":{"interface":"unsafe"},"xhttpSettings":{"path":"/path","mode":"auto"}}},
            {"protocol":"freedom"},{"protocol":"blackhole"}]}]"""
        val node = DirectImport.parse(data).nodes.single()
        assertEquals("A",node.title)
        val generated = xrayConfig(node,"192.0.2.1",ProbeLogin(39000,"test"))
        assertFalse(generated.contains("unsafe"))
        assertFalse(generated.contains("private"))
        assertFalse(generated.contains("freedom"))
        assertEquals(1,JSONObject(generated).getJSONArray("outbounds").length())
        val incoming = JSONObject(generated).getJSONArray("inbounds")
        assertEquals("tun",incoming.getJSONObject(0).text("protocol"))
        assertEquals("127.0.0.1",incoming.getJSONObject(1).text("listen"))
        assertEquals("password",incoming.getJSONObject(1).child("settings").text("auth"))
    }

    @Test fun largeSubscriptionFormats() {
        val trojan = "trojan://p%2Bss@relay.example:443?type=grpc&serviceName=tunnel"
        val ss = "ss://"+b64("aes-128-gcm:example")+"@relay.example:8443#SS"
        val vmess = "vmess://"+b64("""{"ps":"WS","add":"example.org","port":443,"id":"$id","net":"ws","tls":"tls","path":"/ws"}""")
        val list = DirectImport.parse(listOf(xhttp,basic,trojan,ss,vmess).joinToString("\n"))
        assertEquals(5,list.nodes.size)
        assertEquals("p+ss", JSONObject(list.nodes[2].outbound).child("settings").text("password"))
        val testDir = System.getenv("FOCSQ_LOCAL_CORE_QA") ?: return
        val dir = File(testDir)
        for ((ix,n) in list.nodes.withIndex()) {
            File(dir,"sample-$ix.json").writeText(xrayConfig(n,"192.0.2.1",ProbeLogin(39980,"mock")))
        }
        val guest = DirectImport.parse(File(dir,"guest-link").readText()).nodes.single()
        File(dir,"client.json").writeText(xrayConfig(guest,"127.0.0.1",ProbeLogin(39980,"localcheck")))
    }

    @Test fun clashYamlReality() {
        val data = """
            proxies:
              - name: Example
                server: edge.example
                port: 443
                type: vless
                uuid: $id
                network: xhttp
                servername: public.example
                reality-opts: { public-key: "$key", short-id: "00ff" }
                xhttp-opts: { path: /x, mode: stream-one }
        """.trimIndent()
        val n = DirectImport.parse(data).nodes.single()
        assertEquals("reality",n.security)
        assertEquals("xhttp",n.transport)
        assertEquals("stream-one",JSONObject(n.outbound).child("streamSettings").child("xhttpSettings").text("mode"))
    }

    @Test fun malformedAndEmptyFeedsAreRejected() {
        for (invalid in listOf("https://example.invalid", "{}", "[]", "not a node", xhttp.replace(key,"short"),
            xhttp.replace("03ab","xyz"),basic.replace("443","99999"),basic.replace("tcp","unsupported"),
            """{"outbounds":[{"protocol":"freedom"}]}""","[".repeat(5000)+"0"+"]".repeat(5000))) {
            assertTrue(runCatching { DirectImport.parse(invalid) }.isFailure)
        }
    }

    @Test fun ipv6AndVlessEncryptionPreserved() {
        val url = basic.replace("one.example","[2001:db8::123]") + "&encryption=random%2Bvalue&flow=xtls-rprx-vision"
        val n = DirectImport.parse(url).nodes.single()
        assertEquals("2001:db8::123",n.host)
        assertEquals("random+value",JSONObject(n.outbound).child("settings").text("encryption"))
    }

    @Test fun scanUsesPublicTargetsAndSortsReachableNodes() {
        for (address in listOf("127.0.0.1","169.254.169.254","10.0.0.1","192.168.10.1","::1","fc00::23")) {
            assertFalse(publicAddress(InetAddress.getByName(address)))
        }
        val nodes = DirectImport.parse(xhttp+"\n"+basic+"\n"+basic.replace("one.","more.")).nodes
        val scores = mapOf(nodes[1].address to Sample(18,"192.0.2.1"),nodes[0].address to Sample(53,"192.0.2.2"))
        assertEquals(listOf(nodes[1],nodes[0]),ordered(nodes,scores))
    }

    @Test fun radioNeverOverridesACustomDataState() {
        assertEquals(DataAction.NONE,dataAction(true,true,false,false,5,null))
        assertEquals(DataAction.NONE,dataAction(true,false,false,false,5,null))
        assertEquals(DataAction.NONE,dataAction(true,true,true,true,5,null))
        assertEquals(DataAction.DISABLE,dataAction(true,true,false,true,5,null))
        assertEquals(DataAction.RESTORE,dataAction(true,false,false,false,5,5))
        assertEquals(DataAction.RESTORE,dataAction(false,true,false,false,5,5))
        assertEquals(DataAction.RELEASE,dataAction(true,false,false,true,5,5))
        assertEquals(DataAction.OTHER_SIM,dataAction(true,false,false,false,6,5))
    }
}
