package com.csqtt.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

internal class NetworkPauseGate {
    private val paused = MutableStateFlow(false)
    val waiting = paused.asStateFlow()

    fun pause(): Boolean = paused.compareAndSet(false, true)
    fun resume(): Boolean = paused.compareAndSet(true, false)
    fun isPaused(): Boolean = paused.value
    fun reset() { paused.value = false }
    fun restore() { paused.value = true }

    suspend fun awaitOnline() {
        paused.first { !it }
    }
}

internal fun isRouteFailure(message: String): Boolean =
    message.contains("Network is unreachable", ignoreCase = true) ||
        message.contains("os error 101)", ignoreCase = true) ||
        message.contains("os error 113)", ignoreCase = true) ||
        message.contains("EHOSTUNREACH", ignoreCase = true) ||
        message.contains("ENETUNREACH", ignoreCase = true)
