package com.csqtt.client

internal enum class TunnelStartupStage(val event: String?, val milestone: String, val waiting: String) {
    WAITING_FOR_CREDENTIALS(null, "", "данные TURN от VK"),
    WAITING_FOR_TURN_OR_PEER("credentials", "Получены данные TURN", "выделение адреса TURN"),
    ALLOCATED("allocated", "Адрес TURN выделен", "создание канала TURN"),
    CHANNEL("channel", "Канал TURN открыт", "подготовку сессии"),
    CONFIG("config_request", "Переход к запросу конфигурации", "конфигурацию туннеля"),
    READY(null, "", ""),
}

internal class TunnelStartupProgress {
    private var furthest = TunnelStartupStage.WAITING_FOR_CREDENTIALS

    @Synchronized fun advance(kind: String): String? {
        val next = TunnelStartupStage.entries.firstOrNull { it.event == kind } ?: return null
        if (next <= furthest) return null
        furthest = next
        return next.milestone
    }

    @Synchronized fun streamReady() {
        furthest = TunnelStartupStage.READY
    }

    @Synchronized fun stage(): TunnelStartupStage = furthest
}
