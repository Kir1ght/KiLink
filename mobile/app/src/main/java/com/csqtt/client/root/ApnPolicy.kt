package com.csqtt.client.root

internal enum class ApnIssue {
    ROOT, TIMEOUT, NO_SIM, NO_APN, AMBIGUOUS, UNSUPPORTED, READ_ONLY, CHANGED, STORAGE, VERIFY, PROVIDER
}

internal class ApnFailure(val issue: ApnIssue) : Exception(issue.name)
private fun requireApn(value: Boolean, issue: ApnIssue) {
    if (!value) throw ApnFailure(issue)
}

internal data class DataSim(val id: Int, val slot: Int?) {
    init { requireApn(id in 0 until Int.MAX_VALUE && (slot == null || slot >= 0), ApnIssue.NO_SIM) }
}

internal data class ApnRow(
    val sim: DataSim,
    val id: Long,
    val network: String,
    val apn: String,
    val auth: Int,
    val edited: Int,
    val types: String,
) {
    init {
        requireApn(id > 0 && network.matches(Regex("[0-9]{5,6}")), ApnIssue.UNSUPPORTED)
        requireApn(apn.matches(Regex("[A-Za-z0-9_.-]{1,100}")) && !apn.equals("null", true), ApnIssue.UNSUPPORTED)
        requireApn(auth in -1..3 && edited in setOf(0, 1, 4), ApnIssue.UNSUPPORTED)
        requireApn(types.matches(Regex("[A-Za-z0-9_*, -]{0,200}")), ApnIssue.UNSUPPORTED)
        val roles = types.lowercase().split(',').map(String::trim)
        requireApn(types.isBlank() || "default" in roles || "*" in roles, ApnIssue.UNSUPPORTED)
    }

    val backupKey get() = "v1.${sim.id}.$id.$network.$apn"
}

internal object ApnCommands {
    private const val CONTENT = "/system/bin/content"
    private const val BASE = "content://telephony/carriers"
    private const val FIELDS = "_id:numeric:apn:authtype:edited:carrier_enabled:user_editable:type"
    private val pattern = Regex(
        """Row:\s*0\s+_id=(\d+),\s*numeric=(\d+),\s*apn=([^,]+),\s*authtype=(-?\d+),\s*""" +
            """edited=(\d+),\s*carrier_enabled=([01]),\s*user_editable=([01]),\s*type=(.*)"""
    )

    fun read(sim: DataSim) =
        "$CONTENT query --user 0 --uri $BASE/preferapn/subId/${sim.id} --projection $FIELDS"

    fun parse(sim: DataSim, output: String): ApnRow {
        val lines = output.lineSequence().map(String::trim).filter { it.startsWith("Row:") }.toList()
        if (lines.isEmpty()) throw ApnFailure(
            if (output.contains("No result", ignoreCase = true)) ApnIssue.NO_APN else ApnIssue.PROVIDER
        )
        requireApn(lines.size == 1, ApnIssue.AMBIGUOUS)
        val fields = pattern.matchEntire(lines.single())?.groupValues ?: throw ApnFailure(ApnIssue.UNSUPPORTED)
        requireApn(fields[6] == "1" && fields[7] == "1", ApnIssue.READ_ONLY)
        return ApnRow(
            sim, fields[1].toLongOrNull() ?: throw ApnFailure(ApnIssue.UNSUPPORTED),
            fields[2], fields[3], fields[4].toIntOrNull() ?: throw ApnFailure(ApnIssue.UNSUPPORTED),
            fields[5].toIntOrNull() ?: throw ApnFailure(ApnIssue.UNSUPPORTED), fields[8].trim()
        )
    }

    fun write(row: ApnRow, target: Int): String {
        requireApn(target in -1..3, ApnIssue.UNSUPPORTED)
        // The row constructor restricts the two text fields to literal, shell-safe values.
        // Preserve the current edited flag. AOSP changes it automatically if omitted.
        val condition = "_id=${row.id} AND numeric='${row.network}' AND apn='${row.apn}' " +
            "AND authtype=${row.auth} AND edited=${row.edited} AND user_editable=1 AND carrier_enabled=1"
        return "$CONTENT update --user 0 --uri $BASE --where \"$condition\" " +
            "--bind authtype:i:$target --bind edited:i:${row.edited}"
    }
}

internal interface AuthHistory {
    fun original(key: String): Int?
    fun store(key: String, auth: Int?): Boolean
}

internal data class ApnState(val row: ApnRow, val original: Int?)
internal class ApnController(
    private val currentSim: () -> DataSim,
    private val execute: (String) -> String,
    private val history: AuthHistory,
) {
    private fun readRow(): ApnRow {
        val sim = currentSim()
        val row = ApnCommands.parse(sim, execute(ApnCommands.read(sim)))
        requireApn(currentSim() == sim, ApnIssue.CHANGED)
        return row
    }

    fun inspect(): ApnState {
        val row = readRow()
        val original = history.original(row.backupKey)
        if (original != null) {
            requireApn(original in -1..3, ApnIssue.STORAGE)
            if (original == row.auth) {
                requireApn(history.store(row.backupKey, null), ApnIssue.STORAGE)
                return ApnState(row, null)
            }
        }
        return ApnState(row, original)
    }

    fun apply(expected: ApnState, requested: Int?, permit: () -> Boolean = { true }): ApnState {
        val target = requested ?: expected.original ?: throw ApnFailure(ApnIssue.STORAGE)
        requireApn(requested == null || requested in 0..3, ApnIssue.UNSUPPORTED)
        val actual = inspect()
        requireApn(expected == actual, ApnIssue.CHANGED)
        val before = actual.row
        if (target == before.auth) return actual
        if (actual.original == null) {
            requireApn(history.store(before.backupKey, before.auth), ApnIssue.STORAGE)
        }
        requireApn(currentSim() == before.sim && permit(), ApnIssue.CHANGED)
        // Retain the backup on timeouts, permission failures and interrupted readbacks.
        execute(ApnCommands.write(before, target))
        val after = readRow()
        requireApn(after == before.copy(auth = target), ApnIssue.VERIFY)
        val original = actual.original ?: before.auth
        if (after.auth == original) {
            requireApn(history.store(before.backupKey, null), ApnIssue.STORAGE)
            return ApnState(after, null)
        }
        return ApnState(after, original)
    }
}
