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
    val domains: String = "",
    val manual: ManualRoutes = ManualRoutes(),
    val ruApps: Set<String> = emptySet(),
) {
    val enabled get() = mode == RuleMode.SIMPLE
    val ruActive get() = enabled && ru && !review
    val classicOverrides get() = !enabled && !review && !manual.empty
    val title get() = when {
        review -> "Требуется проверка"
        !enabled -> mode.title
        ru -> "RU напрямую"
        else -> "Список доменов"
    }
    private val current get() = when {
        !enabled -> manual
        ru -> rules.manual
        else -> ManualRoutes(direct = domains)
    }

    fun xrayRules(context: Context, strict: Boolean) = current.xray(context,rules.takeIf { ruActive },strict)

    fun json(): String {
        check(!review && (enabled || classicOverrides))
        return current.vk(rules.takeIf { ruActive },overlay = classicOverrides)
    }

    private fun validate() {
        require(ruApps.size <= 2048 && ruApps.all { it.length in 1..255 && it.matches(PACKAGE) })
        rules.checked(ruActive)
        ManualRoutes(direct = domains).checked(enabled && !ru,domainsOnly = true)
        manual.checked(!enabled)
    }

    fun writeTo(value: JSONObject): JSONObject {
        validate()
        return value.put("ruDirect",ru).put("ruRules",rules.portable())
            .put("ruApps",org.json.JSONArray(ruApps.sorted()))
            .put("simpleDomains",domains).put("manualRoutes",manual.stored())
    }

    fun save(context: Context) {
        check(SessionSwitch.pending.value == null) { "Идёт смена подключения. Повторите через несколько секунд." }
        check(!review)
        val value = writeTo(JSONObject().put("mode",mode.name))
        prefs(context).edit().putString(KEY,value.toString()).apply()
    }

    companion object {
        private val PACKAGE = Regex("[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)*")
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
            if (!source.has("ruDirect") && !source.has("ruRules")) {
                require(!source.has("simpleDomains") && !source.has("manualRoutes") && !source.has("ruApps"))
                return TrafficProfile(mode)
            }
            val ru = source.get("ruDirect") as Boolean
            return TrafficProfile(mode,ru = ru,
                ruApps = if (!source.has("ruApps")) emptySet() else source.getJSONArray("ruApps").let { array ->
                    (0 until array.length()).map { array.get(it) as String }.toSet()
                },
                rules = RuRouting.parse(source.getJSONObject("ruRules"),false),
                domains = if (source.has("simpleDomains")) source.get("simpleDomains") as String else "",
                manual = if (source.has("manualRoutes")) ManualRoutes.parse(source.getJSONObject("manualRoutes"))
                    else ManualRoutes()).also { it.validate() }
        }

        fun needsReview(context: Context) = read(context).review
        fun warn(context: Context) {
            Toast.makeText(context,"Откройте «Роутинг» и примените новый режим правил трафика.",Toast.LENGTH_LONG).show()
        }
    }
}
