package ru.avtoshield.vpn.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnState(val title: String, val active: Boolean = false) {
    OFF("VPN выключен"), STARTING("Подключение…"), ONLINE("VPN включён", true),
    RECOVERING("Жду сеть…", true), SEARCHING("Поиск сервера…", true),
    STOPPING("Отключение…"), ERROR("Ошибка подключения");

    /** Without a single server nothing goes through a VPN, and the app must not say that it does. */
    fun title(hasServers: Boolean) = if (this == ONLINE && !hasServers) "Включён без серверов" else title
}

class ConnectionState {
    private val current = MutableStateFlow(VpnState.OFF)
    val state = current.asStateFlow()
    private val active = MutableStateFlow(false)
    val running = active.asStateFlow()
    /** SystemClock.elapsedRealtime() of the moment the VPN was turned on, 0 while it is off. */
    @Volatile var sinceMs = 0L
        private set
    @Synchronized fun set(value: VpnState) {
        if (!value.active) sinceMs = 0L else if (sinceMs == 0L) sinceMs = android.os.SystemClock.elapsedRealtime()
        active.value = value.active
        current.value = value
    }
}

internal fun nextCheckMs(stable: Int): Long = when (stable) {
    0 -> 30_000L
    1 -> 90_000L
    2 -> 180_000L
    else -> 300_000L
}
