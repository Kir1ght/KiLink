package com.csqtt.client.direct

import android.content.Context
import android.widget.Toast
import org.json.JSONObject

internal enum class RuleMode(val title: String) {
    SIMPLE("Простой"), CLASSIC("Обычные")
}

internal data class TrafficProfile(val mode: RuleMode = RuleMode.CLASSIC, val review: Boolean = false) {
    val enabled get() = mode == RuleMode.SIMPLE

    // The VK client expects a local profile for app-only routing. Never pass stored rules through.
    fun json(): String {
        check(enabled && !review)
        return """{"global":true,"lan":false,"proxy":[],"direct":[],"block":[]}"""
    }

    fun save(context: Context) {
        check(!Direct.active && !Direct.vkActive && SessionSwitch.pending.value == null) {
            "Сначала остановите подключение"
        }
        check(!review)
        prefs(context).edit().putString(KEY, JSONObject().put("mode",mode.name).toString()).apply()
    }

    companion object {
        private const val KEY = "profile_1"
        private fun prefs(context: Context) = context.getSharedPreferences("traffic", Context.MODE_PRIVATE)

        fun read(context: Context): TrafficProfile {
            val raw = prefs(context).getString(KEY,null) ?: return TrafficProfile()
            val source = runCatching { JSONObject(raw) }.getOrNull()
            val mode = source?.optString("mode")?.let { name -> RuleMode.entries.find { it.name == name } }
            if (mode != null) return TrafficProfile(mode)
            if (source != null && !source.has("mode") && !source.optBoolean("enabled",true)) return TrafficProfile()
            return TrafficProfile(review = true)
        }

        fun needsReview(context: Context) = read(context).review
        fun warn(context: Context) {
            Toast.makeText(context,"Откройте «Роутинг» и примените новый режим правил трафика.",Toast.LENGTH_LONG).show()
        }
    }
}
