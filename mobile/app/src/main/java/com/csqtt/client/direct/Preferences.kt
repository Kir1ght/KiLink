package com.csqtt.client.direct

internal enum class VkWifi(val title: String, val target: Mode? = null) {
    KEEP("Оставить VK"), PAUSE("Пауза VK"),
    MANUAL("Перейти на Direct", Mode.MANUAL), AUTO("Перейти на Auto", Mode.AUTO)
}

internal fun vkWifiPolicy(pause: Boolean, replace: Boolean, manual: Boolean = false) = when {
    pause -> VkWifi.PAUSE
    replace && manual -> VkWifi.MANUAL
    replace -> VkWifi.AUTO
    else -> VkWifi.KEEP
}

internal fun pauseOnSsid(selected: Set<String>, current: String?) =
    selected.isEmpty() || (current != null && current in selected)

internal enum class WifiStart { NONE, IDLE, REPLACE }
internal fun wifiStart(idleStart: Boolean, vk: VkWifi, mobileSession: Boolean, vkActive: Boolean,
                       xrayActive: Boolean, stopped: Boolean, protected: Boolean): WifiStart = when {
    stopped || xrayActive -> WifiStart.NONE
    vkActive -> if (vk.target != null && mobileSession && !protected) WifiStart.REPLACE else WifiStart.NONE
    idleStart -> WifiStart.IDLE
    else -> WifiStart.NONE
}

internal data class HomeLayout(
    val order: List<Mode> = Mode.entries.toList(),
    val hidden: Set<Mode> = emptySet(),
    val compact: Boolean = false,
    val firstOnLaunch: Boolean = false
) {
    val visible get() = order.filterNot(hidden::contains)
    fun initial(saved: Mode) = if (firstOnLaunch || saved in hidden) visible.first() else saved
    fun move(mode: Mode, by: Int): HomeLayout {
        val index = order.indexOf(mode)
        if (index + by !in order.indices) return this
        val list = order.toMutableList()
        list.add(index + by,list.removeAt(index))
        return copy(order = list)
    }
    fun toggle(mode: Mode) = when {
        mode in hidden -> copy(hidden = hidden - mode)
        visible.size > 1 -> copy(hidden = hidden + mode)
        else -> this
    }
    companion object {
        fun read(order: String, hidden: Set<String>, compact: Boolean, first: Boolean): HomeLayout {
            val modes = order.split(',').mapNotNull { name -> Mode.entries.find { it.name == name } }
            val all = (modes + Mode.entries).distinct()
            val hide = all.filter { it.name in hidden }.toSet()
            return HomeLayout(all,if (hide.size == all.size) emptySet() else hide,compact,first)
        }
    }
}
