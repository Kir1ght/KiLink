package com.csqtt.client.direct

import com.csqtt.client.R
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class FeedHttpTest {
    private val url = "https://192.0.2.47:2096/path/private-fixture"
    private val testLink = "vless://97305c7a-89c0-4b00-8673-604f63c64f54@edge.example:443?security=tls#Test"
    private fun encoded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    @Test fun ipPortTokenAndInvisibleClipboardMarkers() {
        assertEquals(url,subscriptionLink("\u200B\uFEFF $url\n\u2060"))
        assertNull(subscriptionLink(testLink))
        for (invalid in listOf("http://server.example/feed","https://user:pass@example.org/",
            "https://192.0.2.1:0/","https://host.example:65536/","$url\r\n$url","https://host.example\\@evil.test/")) {
            assertEquals(R.string.dx_bad_uri, assertThrows(FeedFailure::class.java) {
                subscriptionLink(invalid)
            }.reason)
        }
    }

    @Test fun labelsWithPercentAndExtraMetadata() {
        val link = testLink + " · 70%"
        val content = parseContent("#profile-title: Home\n#support-url: https://panel.example\n" + encoded(link))
        assertEquals("Test · 70%",content.result.nodes.single().title)
        val wrapped = parseContent(encoded(encoded(link)))
        assertEquals(content.result.nodes,wrapped.result.nodes)
    }

    @Test fun jsonAndIndividuallyEncodedLinks() {
        val other = testLink.replace("edge.","second.")
        for (text in listOf("""{"links":["$testLink","$other"]}""",
            """{"data":"${encoded(testLink+"\n"+other)}"}""",
            encoded(testLink + "x") + "\n" + encoded(other))) {
            assertEquals(2,parseContent(text).result.nodes.size)
        }
    }

    @Test fun noRetryOnDeniedOrNetworkFailure() {
        for (exception in listOf(FeedFailure(R.string.dx_denied,403),FeedFailure(R.string.dx_throttle,429),
            SocketTimeoutException(),FeedFailure(R.string.dx_size))) {
            var attempts = 0
            val result = runCatching { download(url,null) { _,_,_ -> attempts++; throw exception } }
            assertSame(exception,result.exceptionOrNull())
            assertEquals(1,attempts)
        }
    }

    @Test fun errorForHtmlEmptyAndOversize() {
        for ((content,id) in listOf("<html>login</html>" to R.string.dx_web_page, " " to R.string.dx_empty_body,
            "1".repeat(MAX_BYTES+1) to R.string.dx_size)) {
            val error = assertThrows(FeedFailure::class.java) { parseContent(content) }
            assertEquals(id,error.reason)
        }
    }

    private fun fixture(san: String, expired: Boolean = false): KeyStore {
        val folder = Files.createTempDirectory("feed-tls").toFile()
        val tmp = File(folder,"fixture.p12")
        val keytool = File(System.getProperty("java.home"),"bin/keytool").absolutePath
        val args = mutableListOf(keytool,"-genkeypair","-noprompt","-alias","feed",
            "-storetype","PKCS12","-keystore",tmp.absolutePath,"-storepass","local-test",
            "-keyalg","EC","-groupname","secp256r1","-dname","CN=fixture.test","-ext","SAN=$san","-validity","2")
        if (expired) args.addAll(listOf("-startdate","-10d"))
        try {
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output,0,process.waitFor())
            return KeyStore.getInstance("PKCS12").apply {
                tmp.inputStream().use { load(it,"local-test".toCharArray()) }
            }
        } finally { folder.deleteRecursively() }
    }

    private class Fixture(val address: String,val pin: String,val requests: List<String>)

    // All endpoints are on loopback. A fresh test certificate is generated per case.
    private fun serve(keys: KeyStore, block: (Fixture) -> Unit) {
        val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        manager.init(keys,"local-test".toCharArray())
        val tls = SSLContext.getInstance("TLS").apply { init(manager.keyManagers,null,null) }
        val host = HttpsServer.create(InetSocketAddress("127.0.0.1",0),0)
        host.httpsConfigurator = HttpsConfigurator(tls)
        val requests = CopyOnWriteArrayList<String>()
        val body = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(encoded(testLink).toByteArray()) }
        }.toByteArray()
        host.createContext("/") { exchange ->
            val route = exchange.requestURI.path
            requests += route
            val agent = exchange.requestHeaders.getFirst("User-Agent").orEmpty()
            fun reply(code: Int, bytes: ByteArray = byteArrayOf()) {
                exchange.sendResponseHeaders(code,bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            when (route) {
                "/start" -> { exchange.responseHeaders.add("Location","/format"); reply(302) }
                "/other" -> { exchange.responseHeaders.add("Location","https://localhost:${host.address.port}/end"); reply(307) }
                "/downgrade" -> { exchange.responseHeaders.add("Location","http://127.0.0.1/plain"); reply(302) }
                "/deny" -> reply(403)
                "/format" -> if (!agent.startsWith("v2rayNG/")) {
                    reply(200,"<html>dashboard</html>".toByteArray())
                } else {
                    exchange.responseHeaders.add("Content-Encoding","gzip")
                    reply(200,body)
                }
                else -> reply(200,body)
            }
        }
        try {
            host.start()
            block(Fixture("https://127.0.0.1:${host.address.port}",
                fingerprint(keys.getCertificate("feed") as X509Certificate),requests))
        } finally { host.stop(0) }
    }

    @Test fun tlsRejectsBeforeRequestAndAcceptsOnlyMatchingLeaf() {
        serve(fixture("DNS:fixture.test")) { f ->
            val secret = f.address + "/private-fixture"
            val first = assertThrows(CertificateReview::class.java) { download(secret,null) }
            assertEquals(f.pin,first.digest)
            assertFalse(first.changed)
            assertFalse(first.toString().contains("private-fixture"))
            val rotated = assertThrows(CertificateReview::class.java) { download(secret,"0".repeat(64)) }
            assertTrue(rotated.changed)
            assertEquals(f.pin,rotated.digest)
            assertTrue(f.requests.isEmpty())
            assertEquals("Test",download(secret,first.digest).result.nodes.single().title)
            assertEquals(listOf("/private-fixture"),f.requests)
            assertThrows(CertificateReview::class.java) { download(secret,null) }
            assertEquals(1,f.requests.size)
        }
    }

    @Test fun redirectsGzipAndHtmlNegotiation() {
        serve(fixture("DNS:fixture.test")) { f ->
            assertEquals("Test",download(f.address+"/start",f.pin).result.nodes.single().title)
            assertEquals(listOf("/start","/format","/start","/format"),f.requests)
            for (route in listOf("/other","/downgrade")) {
                assertEquals(R.string.dx_redirect,assertThrows(FeedFailure::class.java) {
                    download(f.address+route,f.pin)
                }.reason)
            }
            assertEquals(403,assertThrows(FeedFailure::class.java) { download(f.address+"/deny",f.pin) }.status)
            assertEquals(listOf("/other","/downgrade","/deny"),f.requests.takeLast(3))
        }
    }

    @Test fun expiredCertificateCannotBeApproved() {
        serve(fixture("DNS:fixture.test",expired = true)) { f ->
            for (pin in listOf(null,f.pin)) {
                assertEquals(R.string.dx_tls_date,assertThrows(FeedFailure::class.java) {
                    download(f.address+"/expired",pin)
                }.reason)
            }
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun trustedIpUsesStandardValidation() {
        val keys = fixture("IP:127.0.0.1")
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        val local = SSLContext.getInstance("TLS").apply { init(null,tm.trustManagers,null) }
        val saved = HttpsURLConnection.getDefaultSSLSocketFactory()
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(local.socketFactory)
            serve(keys) { f ->
                assertEquals("Test",download(f.address+"/feed",null).result.nodes.single().title)
                assertEquals(listOf("/feed"),f.requests)
                val differentName = f.address.replace("127.0.0.1","localhost") + "/private-fixture"
                val review = assertThrows(CertificateReview::class.java) { download(differentName,null) }
                assertEquals(f.pin,review.digest)
                assertEquals(listOf("/feed"),f.requests)
                assertEquals("Test",download(differentName,review.digest).result.nodes.single().title)
            }
        } finally { HttpsURLConnection.setDefaultSSLSocketFactory(saved) }
    }
}
