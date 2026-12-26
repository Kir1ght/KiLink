package com.csqtt.client.direct

import com.csqtt.client.R
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal fun URL.origin() = "${host.lowercase()}:${if (port == -1) 443 else port}"

internal class CertificateReview(
    val feedId: String,
    val origin: String,
    val digest: String,
    val changed: Boolean
) : IOException()

internal fun fingerprint(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }.uppercase()

// A missing digest means observation only. The handshake MUST fail in that case.
// This manager is used for one connection, never as the process default.
private class FeedTrust(private val expected: String?) : X509TrustManager {
    var observed: X509Certificate? = null
        private set

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException()
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        observed = leaf
        if (expected == null || fingerprint(leaf) != expected) throw CertificateException()
        leaf.checkValidity()
        val usage = leaf.extendedKeyUsage
        if (usage != null && "1.3.6.1.5.5.7.3.1" !in usage && "2.5.29.37.0" !in usage) {
            throw CertificateException()
        }
    }

    fun factory() = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(this@FeedTrust), null)
    }.socketFactory
}

internal fun HttpsURLConnection.verifyFeedCertificate(source: URL, digest: String) {
    require(url.origin() == source.origin() && digest.matches(Regex("[0-9A-F]{64}")))
    val expectedHost = source.host.removeSurrounding("[","]")
    sslSocketFactory = FeedTrust(digest).factory()
    setHostnameVerifier { host, session ->
        host.removeSurrounding("[","]").equals(expectedHost,true) &&
            runCatching { fingerprint(session.peerCertificates[0] as X509Certificate) == digest }
                .getOrDefault(false)
    }
    setRequestProperty("Connection","close")
}

// Inspect only the origin, without the subscription path, query, cookies or HTTP data.
// Even a valid certificate is rejected by this probe before any HTTP request.
internal fun reviewCertificate(source: URL, feedId: String, previous: String?): Nothing {
    val trust = FeedTrust(null)
    val probe = URL(source, "/").openConnection() as HttpsURLConnection
    try {
        probe.connectTimeout = 7000
        probe.readTimeout = 7000
        probe.useCaches = false
        probe.instanceFollowRedirects = false
        probe.sslSocketFactory = trust.factory()
        probe.connect()
    } catch (_: IOException) {
        // Only a certificate captured before rejection can be reviewed.
    } finally {
        probe.disconnect()
    }
    val observed = trust.observed ?: throw FeedFailure(R.string.dx_tls_failed)
    try { observed.checkValidity() }
    catch (_: CertificateException) { throw FeedFailure(R.string.dx_tls_date) }
    val candidate = fingerprint(observed)
    if (candidate == previous) throw FeedFailure(R.string.dx_tls_failed)
    throw CertificateReview(feedId, source.origin(), candidate, previous != null)
}
