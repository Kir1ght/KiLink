package com.csqtt.client.direct

import android.content.Context
import android.widget.Toast
import org.json.JSONObject

internal enum class RuleMode(val title: String) {
    SIMPLE("Простой"), CLASSIC("Обычные")
}

internal data class TrafficProfile(
    val mode: RuleMode = RuleMode.CLASSIC,
    val review: Boolean = false,
    val ru: Boolean = false,
    val rules: RuRouting = RuRouting(),
) {
    val enabled get() = mode == RuleMode.SIMPLE
    val ruActive get() = enabled && ru && !review
    fun xrayRules(context: Context, strict: Boolean) =
        if (ruActive && !strict) rules.xray(context) else null

    fun json(): String {
        check(enabled && !review)
        if (ruActive) return rules.vk()
        return """{"global":true,"lan":false,"proxy":[],"direct":[],"block":[]}"""
    }

    fun save(context: Context) {
        check(!Direct.active && !Direct.vkActive && SessionSwitch.pending.value == null) {
            "Сначала остановите подключение"
        }
        check(!review)
        val value = JSONObject().put("mode",mode.name).put("ruDirect",ru)
            .put("ruRules",rules.checked(ruActive).portable())
        prefs(context).edit().putString(KEY,value.toString()).apply()
    }

    companion object {
        private const val KEY = "profile_1"
        private fun prefs(context: Context) = context.getSharedPreferences("traffic", Context.MODE_PRIVATE)

        fun read(context: Context): TrafficProfile {
            val raw = prefs(context).getString(KEY,null) ?: return TrafficProfile()
            val source = runCatching { JSONObject(raw) }.getOrNull()
            val mode = source?.optString("mode")?.let { name -> RuleMode.entries.find { it.name == name } }
            if (mode != null) return runCatching { from(mode,source) }.getOrElse { TrafficProfile(review = true) }
            if (source != null && !source.has("mode") && !source.optBoolean("enabled",true)) return TrafficProfile()
            return TrafficProfile(review = true)
        }

        fun from(mode: RuleMode, source: JSONObject): TrafficProfile {
            if (!source.has("ruDirect") && !source.has("ruRules")) return TrafficProfile(mode)
            val ru = source.get("ruDirect") as Boolean
            return TrafficProfile(mode,ru = ru,
                rules = RuRouting.parse(source.getJSONObject("ruRules"),mode == RuleMode.SIMPLE && ru))
        }

        fun needsReview(context: Context) = read(context).review
        fun warn(context: Context) {
            Toast.makeText(context,"Откройте «Роутинг» и примените новый режим правил трафика.",Toast.LENGTH_LONG).show()
        }
    }
}
