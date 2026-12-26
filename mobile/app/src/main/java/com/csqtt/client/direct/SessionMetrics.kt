package com.csqtt.client.direct

import android.net.TrafficStats

/** These are UID socket counters, not billing figures or an estimate of payload inside the TUN. */
internal data class IoPoint(val rx: Long,val tx: Long) {
    companion object {
        fun now(): IoPoint {
            val uid = android.os.Process.myUid()
            return IoPoint(TrafficStats.getUidRxBytes(uid),TrafficStats.getUidTxBytes(uid))
        }
    }
    fun since(start: IoPoint): String? =
        if (start.rx < 0 || start.tx < 0 || rx < start.rx || tx < start.tx) null
        else "принято ${(rx-start.rx)/1024} КиБ · передано ${(tx-start.tx)/1024} КиБ"
}
