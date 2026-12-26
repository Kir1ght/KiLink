package com.csqtt.client.direct

import com.csqtt.client.R
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.cert.CertificateException
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal class FeedFailure(val reason: Int, val status: Int = 0) : IOException()
internal data class FeedUsage(val used: Long? = null, val total: Long? = null, val expires: Long? = null)
internal class FeedContent(val raw: String, val result: ImportResult, val usage: FeedUsage = FeedUsage())

// Subscription-Userinfo is untrusted. Keep only bounded numeric fields, never the header itself.
internal fun feedUsage(header: String?): FeedUsage {
    if (header == null || header.length > 1024 || header.any { it == '\r' || it == '\n' }) return FeedUsage()
    val fields = header.split(';').groupBy { it.substringBefore('=').trim().lowercase() }
    fun number(name: String): Long? {
        val value = fields[name]?.singleOrNull()?.substringAfter('=',"")?.trim() ?: return null
        return value.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    }
    val up = number("upload") ?: if ("upload" in fields) null else 0L
    val down = number("download") ?: if ("download" in fields) null else 0L
    val used = if (("upload" in fields || "download" in fields) && up != null && down != null &&
        up <= Long.MAX_VALUE - down) up + down else null
    return FeedUsage(used,number("total")?.takeIf { it > 0 },
        number("expire")?.takeIf { it in 1L..253402300799L }?.times(1000L))
}

internal fun readLimited(input: InputStream): String {
    val result = ByteArrayOutputStream()
    val block = ByteArray(16384)
    while (true) {
        val n = input.read(block)
        if (n < 0) break
        if (result.size() + n > MAX_BYTES) throw FeedFailure(R.string.dx_size)
        result.write(block,0,n)
    }
    return result.toString("UTF-8")
}

internal fun parseContent(input: String): FeedContent {
    if (input.length > MAX_BYTES || input.toByteArray().size > MAX_BYTES) throw FeedFailure(R.string.dx_size)
    val raw = input.trimFeed()
    if (raw.isEmpty()) throw FeedFailure(R.string.dx_empty_body)
    if (raw.startsWith("<")) throw FeedFailure(R.string.dx_web_page)
    val result = try { DirectImport.parse(raw) }
    catch (_: Exception) { throw FeedFailure(R.string.dx_parse_error) }
    return FeedContent(raw, result)
}

private fun validUrl(text: String): URL {
    try {
        if (text.length <= 8192) {
            val uri = URI(text)
            if (uri.scheme.equals("https", true) && uri.rawUserInfo == null &&
                !uri.host.isNullOrEmpty() && (uri.port == -1 || uri.port in 1..65535)) return uri.toURL()
        }
    } catch (_: Exception) {
        // Never propagate an exception containing a secret URL to the UI.
    }
    throw FeedFailure(R.string.dx_bad_uri)
}

internal fun subscriptionLink(text: String): String? {
    val raw = text.trimFeed()
    if (raw.length > 32768 && !raw.startsWith("https://",true)) return null
    val path = listOf("hiddify://import/","happ://add/","v2raytun://import/","streisand://import/")
        .firstOrNull { raw.startsWith(it,true) }
    val wrapped = when {
        path != null -> raw.drop(path.length)
        raw.startsWith("v2rayng://install-config?",true) || raw.startsWith("clash://install-config?",true) ->
            raw.substringAfter('?').split('&').firstOrNull { it.startsWith("url=",true) }?.drop(4)
                ?: throw FeedFailure(R.string.dx_bad_uri)
        else -> null
    }
    val link = if (wrapped == null) raw else {
        val url = try {
            if (wrapped.startsWith("https://",true)) wrapped
            else URLDecoder.decode(wrapped.replace("+","%2B"),"UTF-8")
        } catch (_: IllegalArgumentException) { throw FeedFailure(R.string.dx_bad_uri) }
        if (!url.startsWith("https://",true)) throw FeedFailure(R.string.dx_bad_uri)
        url
    }
    if (link.startsWith("http://", true)) throw FeedFailure(R.string.dx_bad_uri)
    if (!link.startsWith("https://", true)) return null
    if (link.any { it.isISOControl() }) throw FeedFailure(R.string.dx_bad_uri)
    val target = link.substringBefore('#')
    validUrl(target)
    return target
}

private fun readResponse(connection: HttpsURLConnection): String {
    if (connection.contentLengthLong > MAX_BYTES) throw FeedFailure(R.string.dx_size)
    return connection.inputStream.buffered().use { body ->
        body.mark(2)
        val compressed = body.read() == 0x1f && body.read() == 0x8b
        body.reset()
        if (compressed) GZIPInputStream(body).use { readLimited(it) } else readLimited(body)
    }
}

// Some URLConnection implementations report a hostname mismatch as a plain IOException.
private fun IOException.isTlsFailure(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(6).any { cause ->
        val message = cause.message.orEmpty()
        cause is SSLException || cause is CertificateException ||
            message.startsWith("HTTPS hostname wrong:",ignoreCase = true) ||
            (message.startsWith("Hostname ",ignoreCase = true) && message.contains("not verified",ignoreCase = true))
    }

private fun requestFeed(url: String, pin: String?, compatible: Boolean): FeedContent {
    val source = validUrl(url)
    var address = source
    repeat(5) {
        val same = address.origin() == source.origin()
        if (pin != null && !same) throw FeedFailure(R.string.dx_redirect)
        val connection = address.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            connection.useCaches = false
            if (pin != null) connection.verifyFeedCertificate(source,pin)
            connection.setRequestProperty("User-Agent",if (compatible)
                "v2rayNG/1.10.0 (Android; compatible; FOCSQ-Root/2.0.0)" else "FOCSQ-Root/2.0.0 (Android; Xray)")
            connection.setRequestProperty("Accept", if (compatible) "text/plain, */*;q=0.1"
                else "text/plain, application/json, application/yaml, */*;q=0.5")
            connection.setRequestProperty("Accept-Encoding","gzip")
            val status = try { connection.responseCode }
            catch (e: IOException) {
                if (!e.isTlsFailure()) throw e
                if (same) reviewCertificate(source,stableKey(url),pin)
                throw FeedFailure(R.string.dx_tls_failed)
            }
            when (status) {
                301,302,303,307,308 -> {
                    val location = connection.getHeaderField("Location") ?: throw FeedFailure(R.string.dx_redirect)
                    address = try { validUrl(URL(address,location).toExternalForm()) }
                        catch (_: Exception) { throw FeedFailure(R.string.dx_redirect) }
                }
                in 200..299 -> {
                    val usage = feedUsage(connection.getHeaderField("Subscription-Userinfo"))
                    val content = parseContent(readResponse(connection))
                    return FeedContent(content.raw,content.result,usage)
                }
                401,403,404,410 -> throw FeedFailure(R.string.dx_denied,status)
                429 -> throw FeedFailure(R.string.dx_throttle,status)
                in 100..599 -> throw FeedFailure(R.string.dx_http_status,status)
                else -> throw FeedFailure(R.string.dx_network)
            }
        } finally {
            connection.disconnect()
        }
    }
    throw FeedFailure(R.string.dx_redirect)
}

// Retry representation negotiation only, never access denials or TLS/network errors.
internal fun download(url: String, pin: String?) = negotiate { requestFeed(url,pin,it) }

internal fun download(url: String, pin: String?, request: (String,String?,Boolean) -> String) =
    negotiate { parseContent(request(url,pin,it)) }

private fun negotiate(request: (Boolean) -> FeedContent): FeedContent {
    try {
        return request(false)
    } catch (e: FeedFailure) {
        if (e.reason !in listOf(R.string.dx_web_page,R.string.dx_parse_error,R.string.dx_empty_body)
            && e.status != 406) throw e
    }
    return request(true)
}
