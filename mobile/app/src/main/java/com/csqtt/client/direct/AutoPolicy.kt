package com.csqtt.client.direct

import android.content.SharedPreferences

/** null means the entire catalog. An unavailable selection must never broaden to all servers. */
internal data class AutoPolicy(
    val slowMs: Int = 250,
    val targetMs: Int = 150,
    val included: Set<String>? = null,
) {
    init { require(valid(slowMs, targetMs)) }

    fun accepts(node: Node) = included == null || node.key in included

    fun save(prefs: SharedPreferences) {
        prefs.edit().putInt("auto_slow_ms", slowMs).putInt("auto_target_ms", targetMs)
            .putStringSet("auto_included", included?.toSet()).apply()
    }

    companion object {
        const val CHECK_MS = 15_000L
        const val COOLDOWN_MS = 120_000L
        fun valid(slow: Int, target: Int) = slow in 50..1500 && target in 1 until slow

        fun read(prefs: SharedPreferences): AutoPolicy {
            val slow = prefs.getInt("auto_slow_ms", 250)
            val target = prefs.getInt("auto_target_ms", 150)
            val keys = prefs.getStringSet("auto_included", null)?.toSet()
            return if (valid(slow, target)) AutoPolicy(slow, target, keys) else AutoPolicy(included = keys)
        }
    }
}

internal enum class HealthAction { KEEP, FIND_FASTER, RECOVER }

/** A missing TCP sample is not evidence that a functioning tunnel has failed. */
internal class AutoHealth(private val policy: AutoPolicy, private val waitUntil: Long) {
    private var failures = 0
    private var slow = 0
    private var lastMs = 0
    private var retryAt = waitUntil

    fun check(online: Boolean, ms: Int?, now: Long): HealthAction {
        failures = if (online) 0 else failures + 1
        if (failures >= 2) return HealthAction.RECOVER
        if (!online || ms == null || ms < policy.slowMs) {
            slow = 0
            return HealthAction.KEEP
        }
        lastMs = ms
        if (++slow < 2 || now < retryAt) return HealthAction.KEEP
        slow = 0
        retryAt = now + 60_000L
        return HealthAction.FIND_FASTER
    }

    // Recheck both ends after the scan. A single lucky measurement is insufficient.
    fun worthwhile(current: Int?, first: Int, second: Int?): Boolean {
        if (current == null || current < policy.slowMs || second == null) return false
        val faster = maxOf(first, second)
        val slower = minOf(lastMs, current)
        return faster <= policy.targetMs && slower - faster >= 30 && faster * 4 <= slower * 3
    }
}

internal enum class ServerOrder(val title: String) {
    FASTEST("Сначала быстрые"), NAME("По имени"), ORIGINAL("Как в подписке");

    fun sort(nodes: List<Node>, scores: Map<Endpoint, Sample>) = when (this) {
        FASTEST -> nodes.sortedBy { if (it.udpOnly) Int.MAX_VALUE else scores[it.address]?.ms ?: Int.MAX_VALUE }
        NAME -> nodes.sortedBy { it.title.lowercase() }
        ORIGINAL -> nodes
    }
}

internal fun availableNodes(mode: Mode, nodes: List<Node>, selected: String, policy: AutoPolicy) = when (mode) {
    Mode.MANUAL -> nodes.filter { it.key == selected }
    Mode.AUTO -> nodes.filter(policy::accepts)
    Mode.VK -> emptyList()
}
