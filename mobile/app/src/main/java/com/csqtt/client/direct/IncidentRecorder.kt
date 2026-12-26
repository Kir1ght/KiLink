package com.csqtt.client.direct

import android.os.SystemClock
import com.csqtt.client.TunnelManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

internal enum class VkPhase(val label: String) {
    OFF("выключен"), STARTING("запуск"), RUNNING("запущен"), PAUSED("пауза Wi-Fi"), STOPPING("остановка")
}

private fun vkPhase(running: Boolean, starting: Boolean, stopping: Boolean, paused: Boolean) = when {
    stopping -> VkPhase.STOPPING
    paused -> VkPhase.PAUSED
    starting -> VkPhase.STARTING
    running -> VkPhase.RUNNING
    else -> VkPhase.OFF
}

// Only these two enums cross the boundary into the recorder. Never keep Status or Node.
internal data class TunnelPhases(val direct: Stage, val vk: VkPhase) {
    fun describe(): String {
        val label = when (direct) {
            Stage.OFF -> "выключен"
            Stage.STARTING -> "запуск"
            Stage.WAIT -> "ожидание сети"
            Stage.SELECTING -> "выбор сервера"
            Stage.VERIFY -> "проверка"
            Stage.ONLINE -> "подключён"
            Stage.BLOCKED -> "блокировка"
            Stage.FAILED -> "ошибка"
        }
        return "Прямой/Авто: $label · VK: ${vk.label}"
    }
}

internal fun currentPhases() = TunnelPhases(Direct.status.value.stage, with(TunnelManager) {
    vkPhase(running.value, starting.value, stopping.value, autoPausedForWifi.value)
})

internal data class IncidentState(val recording: Boolean, val count: Int, val secondsLeft: Int)

internal class IncidentWindow(private val started: Long) {
    private data class Entry(val second: Long, val phases: TunnelPhases, val disconnected: Boolean)
    private val entries = ArrayDeque<Entry>()
    private var recording = true

    fun stop() { recording = false }

    fun clear() {
        stop()
        entries.clear()
    }

    fun state(now: Long): IncidentState? {
        val elapsed = now - started
        if (elapsed !in 0L until 600_000L) clear()
        if (!recording && entries.isEmpty()) return null
        return IncidentState(recording, entries.size, 600 - (elapsed / 1000).toInt())
    }

    fun add(now: Long, phases: TunnelPhases) {
        if (state(now)?.recording != true) return
        val last = entries.lastOrNull()?.phases
        if (last == phases) return
        val disconnected = (last?.direct == Stage.ONLINE && phases.direct != Stage.ONLINE) ||
            (last?.vk == VkPhase.RUNNING && phases.vk != VkPhase.RUNNING)
        if (entries.size == 40) entries.removeFirst()
        entries.addLast(Entry((now - started) / 1000, phases, disconnected))
    }

    fun report(now: Long): String? {
        if (state(now) == null || entries.isEmpty()) return null
        return entries.joinToString("\n", prefix = "KiLink · состояния с начала записи\n") {
            val marker = if (it.disconnected) "выход из активного состояния · " else ""
            "+${it.second} с · $marker${it.phases.describe()}"
        }
    }
}

internal object IncidentRecorder {
    private val view = MutableStateFlow<IncidentState?>(null)
    val state = view.asStateFlow()
    private var window: IncidentWindow? = null
    private var observer: Job? = null
    private var expiry: Job? = null

    @Synchronized fun consent() {
        if (window != null) return
        val now = SystemClock.elapsedRealtime()
        val session = IncidentWindow(now)
        window = session
        session.add(now, currentPhases())
        view.value = session.state(now)
        observer = Direct.scope.launch {
            val vk = with(TunnelManager) {
                combine(running, starting, stopping, autoPausedForWifi) { on, start, stop, pause ->
                    vkPhase(on, start, stop, pause)
                }
            }
            combine(Direct.status.map { it.stage }.distinctUntilChanged(), vk) { stage, phase ->
                TunnelPhases(stage, phase)
            }.collect { update(session, it) }
        }
        expiry = Direct.scope.launch {
            while (true) {
                delay(1000)
                update(session)
            }
        }
    }

    // Ignore late callbacks from a cancelled recording, even after fresh consent.
    @Synchronized private fun update(session: IncidentWindow, phases: TunnelPhases? = null) {
        if (window !== session) return
        val now = SystemClock.elapsedRealtime()
        if (phases != null) session.add(now, phases)
        val next = session.state(now)
        if (next == null) delete() else view.value = next
    }

    @Synchronized fun stop() {
        observer?.cancel()
        observer = null
        window?.let { it.stop(); update(it) }
    }

    @Synchronized fun delete() {
        observer?.cancel()
        observer = null
        expiry?.cancel()
        expiry = null
        window?.clear()
        window = null
        view.value = null
    }

    @Synchronized fun report(): String? {
        val text = window?.report(SystemClock.elapsedRealtime())
        if (text == null) delete()
        return text
    }
}
