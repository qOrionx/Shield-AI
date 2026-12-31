package ru.avtoshield.vpn.ui

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.app.Application
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.delay
import android.os.SystemClock
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppSettings
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.vpn.AvtoShieldVpnService

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AvtoShieldApp
    val brain = app.brain

    val vpnRunning = brain.vpnRunning
    val networkMode = brain.networkMode
    val networkLabel = brain.networkLabel
    val networkId = brain.networkId
    val rootAvailable = brain.rootAvailable
    val scanning = brain.scanning
    val scanProgress = brain.scanProgress
    val wlCheckStatus = brain.wlCheckStatus
    val huntStatus = brain.huntStatus
    val appStates = brain.appStates
    val servers = brain.servers
    val refreshing = brain.refreshing
    val subscriptions = brain.subscriptions
    val rules = brain.rules
    val settings = brain.settings
    val logs = brain.logs
    val dpiList = brain.dpiList

    val searching = MutableStateFlow(false)
    /** Results of the automatic search, of the full check and of the button of one server are the same marks. */
    val serverResults = flow { while (true) { emit(brain.serverResults()); delay(700) } }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), brain.serverResults())
    val checked: StateFlow<ru.avtoshield.vpn.brain.BrainController.Check?> = brain.checked
    /** The server that is being checked by its own button. */
    val checking = MutableStateFlow<String?>(null)
    private val changes = Dispatchers.IO.limitedParallelism(1)
    val sharing = app.sharing.info
    val updates = app.updates
    val modem = app.modem.state

    fun refreshModem() = viewModelScope.launch(Dispatchers.IO) {
        if (rootAvailable.value) { app.modem.refresh(); ru.avtoshield.vpn.vpn.ModemTileService.offer(app, app.modem.state.value.available) }
    }

    // Not in viewModelScope: the search must finish even if the screen is closed.
    fun tuneModem(search: Boolean) = kotlin.concurrent.thread(name = "modem") { if (search) app.modem.search() else app.modem.allBands() }

    fun toggleShare(enabled: Boolean) = viewModelScope.launch(changes) {
        if (enabled && vpnRunning.value) app.sharing.start(brain) else app.sharing.stop()
    }

    val stats = flow {
        var before = app.goCore.traffic()
        var at = SystemClock.elapsedRealtime()
        while (true) {
            delay(1000)
            val now = SystemClock.elapsedRealtime()
            val current = app.goCore.traffic()
            fun rate(bytes: Long) = speed(bytes.coerceAtLeast(0) * 1000 / (now - at).coerceAtLeast(1))
            emit(Traffic(rate(current.first - before.first), rate(current.second - before.second),
                volume(current.first + current.second)))
            before = current
            at = now
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), Traffic())

    fun checkServer(key: String) {
        if (!vpnRunning.value || !checking.compareAndSet(null, key)) return
        viewModelScope.launch(Dispatchers.IO) {
            try { brain.checkServer(key) } finally { checking.value = null }
        }
    }

    fun checkAllServers() = brain.checkAllServers()

    /** "" - the application chooses. */
    fun chooseServer(key: String) {
        if (!checking.compareAndSet(null, key)) return
        viewModelScope.launch(Dispatchers.IO) {
            try { brain.chooseServer(key) } finally { checking.value = null }
        }
    }

    fun startVpn() {
        app.startForegroundService(
            Intent(app, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START)
        )
    }

    fun stopVpn() {
        app.startService(
            Intent(app, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_STOP)
        )
    }

    fun reportNotLoading() {
        brain.reportAppNotLoading()
    }

    fun scanAllApps() = brain.scanAllApps()

    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            app.refreshInstalledApps()
        }
    }

    fun checkWhitelistNow() {
        viewModelScope.launch(Dispatchers.IO) {
            brain.detectWhitelistMode(immediate = true)
        }
    }

    fun probeSingleApp(pkg: String) {
        if (!vpnRunning.value || !searching.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                brain.probeAndOptimizeApp(pkg, force = true)
                brain.persist()
            } finally { searching.value = false }
        }
    }

    fun setModeOverride(override: ModeOverride) = viewModelScope.launch(changes) { brain.setModeOverride(override) }

    fun updateAppRule(rule: AppRule) = viewModelScope.launch(changes) { brain.updateAppRule(rule) }

    fun resetAppScores(pkg: String) = viewModelScope.launch(changes) { brain.resetAppScores(pkg) }

    /** Text shared by another application or taken from the clipboard. Nothing is added without a confirmation. */
    val offered = MutableStateFlow<ru.avtoshield.vpn.subscription.SharedText?>(null)
    /** An invitation to send reports, waits for the consent of the owner of the phone. */
    /** The question about reports has been passed over in this visit. */
    var askLater by androidx.compose.runtime.mutableStateOf(false)
    val invited = MutableStateFlow<ru.avtoshield.vpn.engine.ReportInvite?>(null)
    val reports = app.reports

    fun offer(text: String) {
        ru.avtoshield.vpn.engine.ReportInvite.find(text.take(20_000))?.let { invited.value = it; return }
        offered.value = ru.avtoshield.vpn.subscription.SharedText.find(text.take(2_000_000))
    }

    suspend fun acceptOffer(found: ru.avtoshield.vpn.subscription.SharedText, name: String): String = withContext(Dispatchers.IO) {
        if (found.serverCount > 0) {
            if (brain.importRawContent(name.ifBlank { "Мои серверы" }, found.servers)) "" else "Эти серверы не удалось прочитать"
        } else if (found.subscriptions.count { brain.addSubscription(name, it, true) } > 0) "" else "Эта подписка уже добавлена"
    }

    suspend fun saveSubscription(name: String, input: String, fromText: Boolean, sendHwid: Boolean) =
        withContext(Dispatchers.IO) {
            if (fromText) brain.importRawContent(name, input)
            else brain.addSubscription(name, input, sendHwid)
        }

    fun removeSubscription(id: String) = viewModelScope.launch(Dispatchers.IO) {
        brain.removeSubscription(id)
    }

    fun toggleSubscriptionHwid(id: String, enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        brain.toggleSubscriptionHwid(id, enabled)
    }

    fun refreshAllSubscriptions() = brain.refreshAllSubscriptions()

    fun updateSettings(transform: (AppSettings) -> AppSettings) = viewModelScope.launch(changes) { brain.updateSettings(transform) }

    /** The way traffic is taken cannot change on the fly: a running VPN is started again. */
    fun setTransparentMode(on: Boolean) = viewModelScope.launch(changes) {
        brain.updateSettings { it.copy(transparentMode = on) }
        if (settings.value.transparentMode != on || !vpnRunning.value) return@launch
        stopVpn()
        withTimeoutOrNull(10_000) { vpnRunning.first { !it } }
        if (AvtoShieldVpnService.consent(app) == null) startVpn()
    }

    fun clearLogs() = brain.clearLogs()

    fun autoTuneDomain(domain: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val netId = brain.networkId.value
            brain.log("DPI", "Ручной автоподбор для $domain...")
            val res = brain.backend.autoTuneDpi(netId, domain, 443, 3500)
            if (res.ok && res.bestStrategy.isNotBlank()) {
                brain.saveDpiStrategy(netId, domain, res.bestStrategy, res.bestLatencyMs)
                brain.log("DPI", "Готово: $domain → ${res.bestStrategy} (${res.bestLatencyMs} ms)")
            } else {
                brain.log("WARN", "Не удалось подобрать DPI-стратегию для $domain")
            }
        }
    }
}

data class Traffic(val down: String = "—", val up: String = "—", val bytes: String = "—")

/** Megabits, as operators and speed tests count. */
fun speed(bytesPerSecond: Long): String {
    val mbit = bytesPerSecond * 8 / 1e6
    return (if (mbit < 0.05) "0" else if (mbit < 9.95) String.format(java.util.Locale("ru"), "%.1f", mbit) else "%.0f".format(mbit)) + " Мбит/с"
}

fun volume(bytes: Long): String = when {
    bytes >= 1073741824L -> "%.1f ГБ".format(bytes / 1073741824.0)
    bytes >= 1048576 -> "%.1f МБ".format(bytes / 1048576.0)
    bytes >= 1024 -> "${bytes / 1024} КБ"
    else -> "$bytes Б"
}
