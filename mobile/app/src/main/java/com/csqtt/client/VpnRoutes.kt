package com.csqtt.client

internal val vkTunSocketName get() = "focsq_kiri_${android.os.Process.myUid()}"

private fun ipv4(text: String): List<Int> {
    val parts = text.split('.')
    require(parts.size == 4)
    return parts.map {
        val n = it.toInt()
        require(n in 0..255 && it == n.toString())
        n
    }
}

/** Android's excludeRoute requires aligned CIDR prefixes. */
internal fun ipv4Prefixes(rule: String): List<String> {
    fun address(value: String) = ipv4(value.trim()).fold(0L) { n, octet -> (n shl 8) + octet }
    fun format(value: Long, prefix: Int) = listOf(24, 16, 8, 0)
        .joinToString(".", postfix = "/$prefix") { ((value ushr it) and 255).toString() }
    if ('-' !in rule) {
        val prefix = rule.substringAfter('/', "32").toInt()
        require(prefix in 1..32)
        val network = address(rule.substringBefore('/')) and (-1L shl (32 - prefix))
        return listOf(format(network, prefix))
    }
    var first = address(rule.substringBefore('-'))
    val last = address(rule.substringAfter('-'))
    require(first <= last && last - first < 0xffffffffL)
    return buildList {
        while (first <= last) {
            val bits = minOf(first.countTrailingZeroBits(), 63 - (last - first + 1).countLeadingZeroBits())
            add(format(first, 32 - bits))
            first += 1L shl bits
        }
    }
}
