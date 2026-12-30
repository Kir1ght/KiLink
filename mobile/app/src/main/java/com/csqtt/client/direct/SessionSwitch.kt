package com.csqtt.client.direct

import android.content.Context
import android.content.Intent
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunVpnService
import com.csqtt.client.TunnelManager
import com.csqtt.client.TunnelService
import com.csqtt.client.buildQuickStartIntent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal fun switchStillAllowed(auto: Boolean, target: Mode, profile: Int?, vkActive: Boolean,
                                xrayActive: Boolean): Boolean {
    // An idle start must never turn into permission to replace another session.
    if (auto && target != Mode.VK && profile == null) return !vkActive && !xrayActive
    return true
}

internal class SwitchIntent {
    @Volatile var generation = 0L
        private set
    var returnProfile: Int? = null
        private set
    fun next(manual: Boolean): Long {
        if (manual) returnProfile = null
        return ++generation
    }
    fun accepted(id: Long, profile: Int?) {
        if (id == generation) returnProfile = profile
    }
}

/** Main-thread owner. Service delivery, not startForegroundService(), acknowledges a start. */
internal object SessionSwitch {
    private val intent = SwitchIntent()
    private var task: Job? = null
    private var validAtDelivery: (() -> Boolean)? = null
    private var draining = false
    private var automatic = false
    private var previousProfile: Int? = null
    private const val ID = "switch_generation"
    val blocking = MutableStateFlow(false)
    val pending = MutableStateFlow<Mode?>(null)
    val notice = MutableStateFlow("")
    val askConsent = MutableStateFlow<Mode?>(null)
    val generation get() = intent.generation
    val returnProfile get() = intent.returnProfile
    val protected get() = Direct.strict.value

    fun stop(ctx: Context): Long {
        val id = intent.next(true)
        draining = false
        task?.cancel()
        automatic = false
        validAtDelivery = null
        askConsent.value = null
        pending.value = null
        notice.value = ""
        ManualStop.record(ctx)
        return id
    }

    fun stopCommand(ctx: Context) = Intent(ctx,TunVpnService::class.java)
        .setAction(Direct.STOP).putExtra(ID,stop(ctx))

    fun acceptStop(ctx: Context, command: Intent): Boolean {
        if (command.hasExtra(ID)) return command.getLongExtra(ID,-1) == generation
        // The persistent notification is an explicit user command at delivery time.
        stop(ctx)
        return true
    }

    fun cancelAuto(ctx: Context) {
        if (automatic || returnProfile != null) stop(ctx)
    }

    fun accept(command: Intent): Boolean {
        if (!command.hasExtra(ID)) return true
        val id = command.getLongExtra(ID,-1)
        if (id != generation || pending.value == null) return false
        if (validAtDelivery?.invoke() != true) {
            pending.value = null
            notice.value = "Сеть или разрешения изменились. Запуск отменён."
            validAtDelivery = null
            return false
        }
        validAtDelivery = null
        intent.accepted(id,previousProfile)
        ManualStop.clear()
        pending.value = null
        automatic = false
        return true
    }

    fun canRelease(command: Intent): Boolean =
        command.getLongExtra(ID,-1) == generation && pending.value != null &&
            Direct.allowGap.value && !protected && validAtDelivery?.invoke() == true

    private suspend fun awaitRelease() {
        if (!draining) return
        check(withTimeoutOrNull(12_000) {
            while (Direct.active || Direct.vkActive || TunVpnService.instance?.vkReleased == false) delay(50)
            check(TunVpnService.instance?.guarding == true)
            true
        } == true)
        draining = false
    }

    fun request(context: Context, target: Mode, auto: Boolean = false, profile: Int? = null,
                valid: () -> Boolean = { true }) {
        val ctx = context.applicationContext
        if (Backup.restoring.get() || (auto && pending.value != null)) return
        if (TrafficProfile.needsReview(ctx)) {
            if (!auto) TrafficProfile.warn(ctx)
            return
        }
        val id = intent.next(!auto)
        task?.cancel()
        validAtDelivery = null
        automatic = auto
        askConsent.value = null
        previousProfile = profile
        pending.value = target
        notice.value = ""
        fun ready() = id == generation && valid() &&
            switchStillAllowed(auto,target,profile,Direct.vkActive,Direct.active) &&
            (target == Mode.VK || Direct.available(target).isNotEmpty()) && android.net.VpnService.prepare(ctx) == null
        task = Direct.scope.launch(Dispatchers.Main) {
            try {
                val store = SettingsStore(ctx)
                val selected = store.activeProfile.first()
                if (profile != null) check(profile == selected)
                val node = Direct.selected.value
                val cmd = if (target == Mode.VK) {
                    TunnelManager.isLoggingEnabled = store.loggingEnabled.first()
                    requireNotNull(buildQuickStartIntent(ctx)).putExtra("switch_profile",selected)
                } else {
                    // An empty installed whitelist cannot form a TUN. Check before releasing VK.
                    withContext(Dispatchers.IO) {
                        AppSelection.xray(ctx)
                    }
                    Intent(ctx,TunVpnService::class.java).setAction(Direct.START)
                        .putExtra("fast",target == Mode.AUTO)
                }
                awaitRelease()
                check(ready())
                val crossing = if (target == Mode.VK) Direct.active else Direct.vkActive
                if (crossing && (protected || !Direct.allowGap.value)) {
                    if (!auto && !protected) askConsent.value = target
                    notice.value = if (protected) "Строгий режим Xray не допускает переход на правила другого транспорта."
                        else "Подтвердите смену режима VPN."
                    return@launch
                }
                if (crossing && target == Mode.VK) {
                    if (!withContext(Dispatchers.IO) { AppSelection.canStartVk(ctx) }) {
                        notice.value = "Переход отменён: выберите установленное приложение для туннеля VK."
                        return@launch
                    }
                }
                validAtDelivery = { node == Direct.selected.value && ready() }
                check(selected == store.activeProfile.first() && validAtDelivery?.invoke() == true)
                if (crossing) {
                    check(Direct.allowGap.value && !protected)
                    val release = if (target == Mode.VK)
                        Intent(ctx,TunVpnService::class.java).setAction(Direct.SWAP)
                    else Intent(ctx,TunnelService::class.java).setAction("SWAP")
                    checkNotNull(ctx.startService(release.putExtra(ID,id)))
                    // Set only on acknowledgement so a superseded SWAP cannot
                    // make the next request wait for a teardown that never ran.
                    check(withTimeoutOrNull(2_000) {
                        while (!draining) delay(25)
                        true
                    } == true)
                    awaitRelease()
                }
                check(selected == store.activeProfile.first() && node == Direct.selected.value && ready())
                checkNotNull(ctx.startForegroundService(cmd.putExtra(ID,id)))
                delay(12_000)
                if (pending.value != null) error("service timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (id == generation) {
                    notice.value = "Переход прерван. Проверьте сеть, профиль и разрешение VPN."
                    deviceEvent("switch_failed",notice.value,true)
                }
            } finally {
                if (id == generation) {
                    pending.value = null
                    validAtDelivery = null
                    automatic = false
                }
            }
        }
    }

    fun beginRelease(command: Intent): Boolean {
        if (!canRelease(command)) return false
        if (TunVpnService.instance?.protectTransition() != true) {
            notice.value = "Не удалось установить защиту перехода. Текущее подключение сохранено."
            return false
        }
        draining = true
        return true
    }

    fun cancelOrStop(ctx: Context) {
        stop(ctx)
        if (Direct.active || blocking.value) Direct.stop(ctx)
        if (Direct.vkActive) ctx.startService(Intent(ctx,TunnelService::class.java).setAction("STOP"))
    }
}
