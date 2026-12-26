package com.csqtt.client

import android.telephony.TelephonyManager

/** Missing permission is not evidence that mobile data is off. */
internal fun TelephonyManager.dataEnabledOrNull(): Boolean? = try {
    isDataEnabled
} catch (_: SecurityException) {
    null
}
