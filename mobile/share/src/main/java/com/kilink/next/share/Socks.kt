package com.kilink.next.share

import java.io.DataInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest

internal data class Lan(val name: String, val ip: Inet4Address, val prefix: Int) {
    override fun toString() = "$name   ${ip.hostAddress}/$prefix"

    fun accepts(peer: InetAddress): Boolean {
        if (peer !is Inet4Address || !peer.isSiteLocalAddress || peer == ip || prefix !in 8..30) return false
        fun bits(addr: InetAddress) = addr.address.fold(0) { v, b -> (v shl 8) or (b.toInt() and 255) }
        val mask = -1 shl (32 - prefix)
        val network = bits(ip) and mask
        return bits(peer) in (network + 1) until (network or mask.inv())
    }
}

// Accept only ordinary IPv4 unicast; also exclude shared, transition, test and documentation space.
internal fun publicIp(ip: InetAddress): Boolean {
    if (ip !is Inet4Address || ip.isSiteLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress) return false
    val (a, b, c) = ip.address.map { it.toInt() and 255 }
    return a in 1..223 && !(a == 100 && b in 64..127) &&
        !(a == 192 && (b == 0 && c in listOf(0, 2) || b == 88 && c == 99)) &&
        !(a == 198 && (b in 18..19 || b == 51 && c == 100)) &&
        !(a == 203 && b == 0 && c == 113)
}

internal class Socks(private val input: DataInputStream, private val out: OutputStream) {
    private fun octet() = input.readUnsignedByte()
    private fun bytes(n: Int) = ByteArray(n).also { input.readFully(it) }

    fun authenticate(password: String): Boolean {
        if (octet() != 5) return false
        val supported = bytes(octet()).contains(2.toByte())
        out.write(byteArrayOf(5, if (supported) 2 else -1))
        if (!supported || octet() != 1) return false
        val user = bytes(octet())
        val secret = bytes(octet())
        val valid = MessageDigest.isEqual(password.toByteArray(), secret) && user.contentEquals("kilink".toByteArray())
        out.write(byteArrayOf(1, if (valid) 0 else 1))
        return valid
    }

    fun destination(resolve: (String) -> Array<out InetAddress>): InetSocketAddress {
        require(octet() == 5 && octet() == 1 && octet() == 0)
        val ip = when (octet()) {
            1 -> InetAddress.getByAddress(bytes(4))
            3 -> {
                val host = String(bytes(octet()), Charsets.US_ASCII).removeSuffix(".")
                require(!host.endsWith(".local", ignoreCase = true))
                require(host.length in 3..253 && '.' in host && host.split('.').all {
                    it.matches(Regex("[A-Za-z0-9-]{1,63}"))
                })
                // Absolute name avoids search suffixes. Connect to the checked address without re-resolution.
                resolve("$host.").first(::publicIp)
            }
            else -> error("Unsupported address")
        }
        require(publicIp(ip))
        val port = (octet() shl 8) or octet()
        require(port > 0)
        return InetSocketAddress(ip, port)
    }

    fun reply(status: Int) = out.write(byteArrayOf(5, status.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
}
