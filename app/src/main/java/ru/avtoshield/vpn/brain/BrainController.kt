package ru.avtoshield.vpn.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.avtoshield.vpn.data.JsonStore
import ru.avtoshield.vpn.engine.ProxyEngineBackend
import ru.avtoshield.vpn.engine.RootNfqwsManager
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.AppSettings
import ru.avtoshield.vpn.model.BrainLogEntry
import ru.avtoshield.vpn.model.DpiStrategyRecord
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.PersistedState
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag
import ru.avtoshield.vpn.model.SubscriptionConfig
import ru.avtoshield.vpn.model.TelemetryEvent
import ru.avtoshield.vpn.subscription.SubscriptionCatalog
import ru.avtoshield.vpn.subscription.isNotice
import ru.avtoshield.vpn.subscription.successors
import ru.avtoshield.vpn.subscription.isSubscriptionUrl
import ru.avtoshield.vpn.subscription.SubscriptionFetcher
import ru.avtoshield.vpn.subscription.SubscriptionParser
import ru.avtoshield.vpn.vpn.ConnectionState
import ru.avtoshield.vpn.vpn.VpnState
import java.util.UUID
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * Central autonomous orchestrator ("Мозг"):
 * - Maintains subscriptions, servers, per-app rules, 2D ScoreMatrix, and per-domain DPI strategies.
 * - Detects WHITELIST mode and automatically disables DPI bypass / root nfqws while WL is active.
 * - Evaluates passive telemetry and triggers instant per-app failover + active probes.
 */
class BrainController(
    private val store: JsonStore,
    val backend: ProxyEngineBackend,
    val rootNfqws: RootNfqwsManager = RootNfqwsManager(),
    private val deviceIdProvider: () -> String = { "android-default" }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeDispatcher = Dispatchers.IO.limitedParallelism(8)
    private val opMutex = Mutex()

    private val loaded = store.load()
    val health = ServerHealth()
    val scoreMatrix = ScoreMatrix(loaded.scores, health).apply { chosen = loaded.settings.chosenServer }
    val dpiStrategies = DpiStrategyManager(loaded.dpiStrategies)
    val whitelistDetector = WhitelistDetector()
    val telemetryEvaluator = TelemetryEvaluator(scoreMatrix)
    val routePlanner = RoutePlanner(scoreMatrix, dpiStrategies)

    private val updater = ru.avtoshield.vpn.subscription.SubscriptionUpdater(backend, deviceIdProvider) { level, text ->
        log(level, text)
    }
    private val _subscriptions = MutableStateFlow(loaded.subscriptions)
    val subscriptions: StateFlow<List<SubscriptionConfig>> = _subscriptions.asStateFlow()

    // Tags are derived from labels, so recompute them: saved ones may come from older rules.
    private val catalog = SubscriptionCatalog(loaded.servers.map {
        if (it.kind.isBlank()) SubscriptionParser.derive(it) else it.copy(tags = SubscriptionParser.detectTags(it.label))
    })
    private val _refreshing = MutableStateFlow(emptySet<String>())
    val refreshing = _refreshing.asStateFlow()
    private val _servers = MutableStateFlow(catalog.routes)
    val servers: StateFlow<List<ServerEntry>> = _servers.asStateFlow()

    private val _rules = MutableStateFlow(loaded.rules)
    val rules: StateFlow<Map<String, AppRule>> = _rules.asStateFlow()

    private val _settings = MutableStateFlow(loaded.settings)
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val connection = ConnectionState()
    val vpnRunning = connection.running
    val hasServers get() = _servers.value.any { it.supported }
    val storageUnavailable get() = store.unavailable
    val storageIssue = MutableStateFlow(if (store.unavailable) "Не удалось открыть хранилище. Данные не перезаписаны." else if (store.recovered) "Восстановлена резервная копия" else "")

    private val _networkMode = MutableStateFlow(whitelistDetector.currentMode(loaded.settings.modeOverride))
    val networkMode: StateFlow<NetworkMode> = _networkMode.asStateFlow()

    private val _networkId = MutableStateFlow("default")
    val networkId: StateFlow<String> = _networkId.asStateFlow()

    private val _networkLabel = MutableStateFlow("Сеть не определена")
    val networkLabel: StateFlow<String> = _networkLabel.asStateFlow()

    private val _rootAvailable = MutableStateFlow(false)
    val rootAvailable: StateFlow<Boolean> = _rootAvailable.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanProgress = MutableStateFlow("")
    val scanProgress: StateFlow<String> = _scanProgress.asStateFlow()

    private val _wlCheckStatus = MutableStateFlow("")
    val wlCheckStatus: StateFlow<String> = _wlCheckStatus.asStateFlow()

    private val _huntStatus = MutableStateFlow("")
    val huntStatus: StateFlow<String> = _huntStatus.asStateFlow()

    /** The server that carries everything without a rule of its own; null when there is none. */
    private val _activeServer = MutableStateFlow<ServerEntry?>(null)
    val activeServer: StateFlow<ServerEntry?> = _activeServer.asStateFlow()
    fun latencyOf(server: ServerEntry): Long = health.ping(server.key) ?: health.latency(server.key) ?: server.globalLatencyMs

    private val _lastActivePkg = MutableStateFlow("")
    val lastActivePkg: StateFlow<String> = _lastActivePkg.asStateFlow()

    private val statistics = AppStatistics()
    val appStates = statistics.states

    /** Technical events for the reports: what, details, whether somebody could notice. No sites, applications or names of servers. */
    @Volatile var report: (String, String, Boolean) -> Unit = { _, _, _ -> }
    private val diagnostics = Diagnostics()
    val logs = diagnostics.logs

    private val _dpiList = MutableStateFlow(dpiStrategies.allRecords())
    val dpiList: StateFlow<List<DpiStrategyRecord>> = _dpiList.asStateFlow()

    private val appLabels = ConcurrentHashMap<String, String>()
    private val appIsSystem = ConcurrentHashMap<String, Boolean>()
    /** What is loaded in the core and through which server, "" - directly. */
    private val loadedServerCache = ConcurrentHashMap<String, List<String>>()
    private val autoTuningInFlight = ConcurrentHashMap.newKeySet<String>()
    private val lastActiveProbeMs = ConcurrentHashMap<String, Long>()
    private val failedProbeBackoffUntilMs = ConcurrentHashMap<String, Long>()
    private val lastRoutineWlLogMs = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var pendingNetworkCheckJob: Job? = null

    private val hunter = ServerHunter(health, openPorts = { backend.openPorts(it) }) { probeDirectly(it.key, 4500) }
    private val hunting = java.util.concurrent.atomic.AtomicBoolean(false)
    private val checkingDefault = java.util.concurrent.atomic.AtomicBoolean(false)
    private val vpnFailures = HashMap<String, java.util.ArrayDeque<Long>>()
    private var lastDefaultProbeMs = 0L
    private val droppedKeys = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var nextHuntMs = 0L
    /** Name of the operator of the SIM used for data, "" on Wi-Fi: providers put it into server names. */
    @Volatile private var operatorName = ""
    private val lastGood = java.util.concurrent.ConcurrentHashMap(loaded.lastGood)
    private val checkedAt = java.util.concurrent.ConcurrentHashMap(loaded.checkedAt)
    /** Hundreds of small requests are allowed now: not paid for by the megabyte, and the battery is not low. */
    @Volatile var canCheckAll: () -> Boolean = { false }
    /** Subscription id -> when and how many times in a row it was refreshed because its servers went silent. */
    private val earlyRefresh = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    /** Current server: kept while it works, so that connections do not jump between servers of similar speed. */
    @Volatile private var preferred = ""
    @Volatile private var persistJob: Job? = null

    @Volatile
    private var defaultVpnKey: String = ""

    @Volatile
    private var hasGlobalIpv6: Boolean = false
    @Volatile private var networkDns: String? = null

    init {
        if (loaded.settings.run { rootNfqwsEnabled || transparentMode }) scope.launch {
            _rootAvailable.value = rootNfqws.isRootAvailable()
            if (_rootAvailable.value) {
                log("INFO", "Обнаружен root (su): доступен опциональный режим ядра nfqws")
            }
        }
        // Seed initial state from persisted servers.
        refreshDefaultVpnKey()
    }

    fun registerInstalledApps(apps: List<Triple<String, String, Boolean>>) {
        val before = appStates.value
        val next = before.toMutableMap()
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rls = _rules.value
        for ((pkg, label, isSys) in apps) {
            appLabels[pkg] = label
            appIsSystem[pkg] = isSys
            if (pkg !in next) {
                val dec = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rls[pkg], srvs)
                next[pkg] = AppRuntimeState(
                    packageName = pkg,
                    appLabel = label,
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    isSystem = isSys
                )
            }
        }
        statistics.mergeNew(next)
    }

    fun setVpnRunning(running: Boolean) {
        connection.set(if (running) VpnState.ONLINE else VpnState.STOPPING)
        if (!running) {
            pendingNetworkCheckJob?.cancel()
            loadedServerCache.clear()
            health.reset()
            routePlanner.sites.clear()
            nextHuntMs = 0L
            _networkId.value = "default"
            networkDns = null
            if (rootNfqws.isRunning) {
                rootNfqws.stop()
                log("DPI", "Root nfqws остановлен вместе с VPN")
            }
        }
        if (running) {
            syncRootNfqwsForMode(_networkMode.value)
        }
    }

    fun onNetworkChanged(newNetId: String, label: String, localDns: String?, hasIpv6: Boolean = false, operator: String = "") {
        operatorName = operator
        if (newNetId == "net:unknown") {
            pendingNetworkCheckJob?.cancel()
            _networkId.value = newNetId
            _networkLabel.value = label
            return
        }
        val prevNetId = _networkId.value
        val changed = newNetId != prevNetId
        val dnsChanged = localDns != networkDns
        val v6Changed = hasIpv6 != hasGlobalIpv6
        _networkId.value = newNetId
        _networkLabel.value = label
        hasGlobalIpv6 = hasIpv6
        networkDns = localDns?.takeIf { it.isNotBlank() }
        if (changed) {
            // Keep whitelistDetector aligned with current _networkMode so the immediate probe below
            // always triggers applyNetworkMode() on a real mode change (never sticks in old WHITELIST).
            whitelistDetector.resetOnNetworkChange(_networkMode.value)
            routePlanner.sites.clear()
            health.reset()
            health.network = "$newNetId|$operator"
            speedAfterMs = 0L
            nextHuntMs = 0L
            // Preserve persisted DPI cooldowns across cold-start ("default" -> actual network);
            // only clear them when genuinely switching from one real network to another.
            if (prevNetId != "default") {
                scoreMatrix.clearDpiCooldown()
                telemetryEvaluator.clear()
            }
            val dnsInfo = if (!localDns.isNullOrBlank()) ", DNS=$localDns" else ""
            report("сеть", label + operatorName.let { if (it.isBlank()) "" else ", $it" } + ", IPv6 ${if (hasIpv6) "есть" else "нет"}", newNetId == "net:unknown")
            log("INFO", "Смена сети: $label ($newNetId$dnsInfo, IPv6=${if (hasIpv6) "да" else "нет"})")
            // Push updated LocalDNS/NetworkID/HasIPv6 into gVisor immediately before WL HTTP probes run.
            syncTunConfig()
            // Streams shared by connections (XHTTP, gRPC) are tied to the old network: start with fresh ones.
            if (prevNetId != "default") {
                loadedServerCache.keys.filter { it != scoreMatrix.steady }.forEach(::unloadServer)
                scope.launch { checkSteady() }
            }
            // Debounce WL probe by 1.5s on real network switches so Wi-Fi <-> LTE handoff, routes,
            // and DNS finish settling before RU/global probes run.
            pendingNetworkCheckJob?.cancel()
            val delayMs = if (prevNetId == "default") 0L else 1_500L
            _wlCheckStatus.value = if (delayMs > 0L) {
                "Смена сети, проверяю..."
            } else {
                "Определяю режим сети..."
            }
            pendingNetworkCheckJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                detectWhitelistMode(immediate = true)
                syncTunConfig()
                checkDefaultServer()
            }
        } else if (v6Changed || dnsChanged) {
            syncTunConfig()
        }
    }

    fun selectRouteForFlow(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): RouteDecision {
        val cleanPkg = pkg.ifBlank { "unknown" }
        if (cleanPkg != "unknown") {
            _lastActivePkg.value = cleanPkg
        }
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rule = _rules.value[cleanPkg]
        var dec = routePlanner.decide(cleanPkg, domain, dstIp, dstPort, proto, mode, netId, rule, srvs)

        // Ensure chosen VPN server is hot-loaded inside the single xray-core instance.
        if (dec.kind == RouteKind.VPN && !ensureServerLoaded(dec.serverKey)) {
            dec = RouteDecision(RouteKind.BLOCK)
            if (rule?.mode != AppRuleMode.PIN_SERVER) triggerAppProbe(cleanPkg, skipDirectAndDpi = true)
        }

        // Record lightweight runtime snapshot (without spamming StateFlow on unknown packets).
        if (cleanPkg != "unknown") {
            val prev = appStates.value[cleanPkg]
            val rec = scoreMatrix.get(cleanPkg, if (dec.kind == RouteKind.VPN) dec.serverKey else dec.kind.name)
            val domains = if (domain.isNotBlank()) {
                (listOf(domain) + (prev?.recentDomains ?: emptyList())).distinct().take(6)
            } else {
                prev?.recentDomains ?: emptyList()
            }
            if (prev == null || prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null } || prev.recentDomains != domains) {
                val routeChanged = prev != null && (prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null })
                val updated = (prev ?: AppRuntimeState(
                    packageName = cleanPkg,
                    appLabel = appLabels[cleanPkg] ?: cleanPkg,
                    isSystem = appIsSystem[cleanPkg] ?: false
                )).copy(
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    score = rec.score,
                    recentDomains = domains,
                    lastReason = if (routeChanged) "" else prev?.lastReason.orEmpty(),
                    lastActiveMs = System.currentTimeMillis()
                )
                statistics.modify(cleanPkg) { latest ->
                    if (latest == null) updated else updated.copy(
                        txBytes = latest.txBytes, rxBytes = latest.rxBytes,
                        latencyMs = if (routeChanged) 0 else latest.latencyMs
                    )
                }
            }
        }

        return dec
    }

    private fun staysDirect(pkg: String, domain: String): Boolean =
        (_rules.value[pkg]?.mode ?: AppRuleMode.AUTO) == AppRuleMode.AUTO &&
            (SeedRules.classifyPackage(pkg) == SeedRules.AppProfile.RU_DIRECT || SeedRules.isRussianDomain(domain))

    private val slowOpenings = ConcurrentHashMap<String, Long>()

    /** Once may be an accident, twice in ten minutes is how this network treats the site. */
    private fun noteSlowOpening(domain: String, now: Long) {
        if (slowOpenings.size > 200) slowOpenings.clear()
        val before = slowOpenings.put(domain, now) ?: return
        if (now - before in 1_000L..600_000L) routePlanner.markAutoVpnDomain(domain, ttlMs = 3600_000L, nowMs = now)
    }

    fun onTelemetryBatch(events: List<TelemetryEvent>) {
        val now = System.currentTimeMillis()
        val mode = _networkMode.value
        val stale = mutableSetOf<Int>()
        val debug = android.util.Log.isLoggable("ShieldAI", android.util.Log.DEBUG)
        for ((index, ev) in events.withIndex()) {
            if (debug) {
                val key = ev.route.removePrefix("VPN:")
                val kind = _servers.value.firstOrNull { it.key == key }?.kind.orEmpty() + if (key == scoreMatrix.steady) "*" else ""
                android.util.Log.d("ShieldAI", "[EV] ${ev.pkg} ${ev.domain}:${ev.dstPort}/${ev.proto} ${if (key == ev.route) key else "VPN $kind"} ${ev.outcome} ${ev.latencyMs} мс ↑${ev.txBytes} ↓${ev.rxBytes}")
            }
            noteVpnOutcome(ev, now)
            noteSite(ev, now)
            val pkg = ev.pkg
            val hasPkg = pkg.isNotBlank() && pkg != "unknown"
            val prev = if (hasPkg) appStates.value[pkg] else null
            val staleDpi = hasPkg && TelemetryEvaluator.isStaleDpiEvent(
                ev = ev,
                mode = mode,
                ruleMode = _rules.value[pkg]?.mode,
                currentRoute = prev?.currentRoute,
                dpiBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, now)
            )
            // The way past inspection cost seconds and a server has opened the site: next time it goes there at once.
            if (ev.route == "DPI_BYPASS" && ev.error == OPENED_THROUGH && ev.domain.isNotBlank() && _rules.value[pkg]?.mode != AppRuleMode.FORCE_DPI)
                noteSlowOpening(ev.domain, now)
            if (ev.route == "DPI_BYPASS" && ev.outcome != "open" && ev.outcome != "ok" && ev.outcome != "tls_ok") {
                if (staleDpi) {
                    log("INFO", "Устаревший сокет DPI (${ev.strategy}) на ${ev.domain.ifBlank { ev.dstIp }} [$pkg]: ${ev.outcome}", pkg)
                } else {
                    log("DPI", "Сбой DPI (${ev.strategy}) на ${ev.domain.ifBlank { ev.dstIp }} [${pkg.ifBlank { "uid?" }}]: ${ev.outcome} tx=${ev.txBytes} rx=${ev.rxBytes} ${ev.error}", pkg)
                }
            }
            if (!hasPkg) continue
            if (staleDpi) {
                stale += index
                continue
            }
            // Russian applications and sites stay direct: the core itself repeats an unanswered request through a
            // server, site by site. One dead address must not move the whole application to a server.
            if (ev.outcome != "open" && ev.outcome != "ok" && ev.outcome != "tls_ok" && staysDirect(pkg, ev.domain)) continue
            val action = telemetryEvaluator.onEvent(ev, now)
            if (action.shouldFailover) {
                val ruleMode = _rules.value[pkg]?.mode
                // Never override an explicit user PIN_SERVER or react to idle push-notification blackholes.
                if (ruleMode == AppRuleMode.PIN_SERVER || ruleMode == AppRuleMode.BLOCK || ruleMode == AppRuleMode.FORCE_DIRECT || ev.domain == "notifications-pa.googleapis.com") {
                    continue
                }
                log("SWITCH", "Автопереключение для ${appLabels[pkg] ?: pkg} [${ev.route}]: ${action.reason}", pkg)
                // Browsers visit both RU (DIRECT) and blocked foreign sites in the same package:
                // learn the failing non-RU TCP domain as VPN instead of breaking the whole browser or falsely
                // probing connectivitycheck.gstatic.com over DPI. Ignore WebRTC STUN/TURN UDP probes.
                if (SeedRules.isBrowserPackage(pkg) && ev.domain.isNotBlank() &&
                    ev.proto != "udp" &&
                    !ev.domain.lowercase().startsWith("stun.") &&
                    !ev.domain.lowercase().startsWith("turn.") &&
                    !SeedRules.isRussianDomain(ev.domain) &&
                    (ev.route == ScoreMatrix.ROUTE_DIRECT || ev.route == ScoreMatrix.ROUTE_DPI)
                ) {
                    val before = routePlanner.isAutoVpnDomain(ev.domain, now)
                    routePlanner.markAutoVpnDomain(ev.domain, nowMs = now)
                    if (!before && routePlanner.isAutoVpnDomain(ev.domain, now)) {
                        if (defaultVpnKey.isNotBlank()) ensureServerLoaded(defaultVpnKey)
                        log("SWITCH", "Браузер: домен ${ev.domain} переведён на VPN (остальные сайты не затронуты)", pkg)
                    }
                    continue
                }
                if (SeedRules.isVendorBackgroundPackage(pkg)) {
                    continue
                }
                if (action.shouldAutoTuneDpi && _networkMode.value == NetworkMode.NORMAL) {
                    // TelemetryEvaluator already benched ROUTE_DPI right before returning shouldAutoTuneDpi=true,
                    // so pass fromTelemetry=true to run autoTuneDpi and escalate to VPN if needed.
                    triggerDomainAutoTune(ev.domain, pkg, failedStrategy = ev.strategy, fromTelemetry = true)
                } else if (ev.route == ScoreMatrix.ROUTE_DPI) {
                    // Bare-IP DPI blackhole (e.g. googlevideo IP without SNI): escalate straight to VPN
                    // instead of probing www.youtube.com/generate_204 and clearing the DPI cooldown.
                    triggerAppProbe(pkg, skipDirectAndDpi = true)
                } else {
                    triggerAppProbe(pkg)
                }
            }
        }
        statistics.applyBatch(events, stale, now)
    }

    private fun triggerDomainAutoTune(
        domain: String,
        pkg: String = "",
        failedStrategy: String = "",
        fromTelemetry: Boolean = false
    ) {
        if (domain.isBlank()) return
        if (!fromTelemetry && pkg.isNotBlank() && _rules.value[pkg]?.mode != AppRuleMode.FORCE_DPI &&
            scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI)
        ) {
            return
        }
        if (!autoTuningInFlight.add(domain)) return
        val netId = _networkId.value
        scope.launch {
            try {
                log("DPI", "Автоподбор DPI-стратегии для $domain ($netId)...")
                val res = backend.autoTuneDpi(netId, domain, 443, 3500)
                if (res.ok && res.bestStrategy.isNotBlank() && res.bestStrategy != failedStrategy) {
                    dpiStrategies.save(netId, domain, res.bestStrategy, res.bestLatencyMs, ok = true)
                    backend.setDpiStrategy(netId, domain, res.bestStrategy)
                    _dpiList.value = dpiStrategies.allRecords()
                    persist()
                    log("DPI", "Найдена стратегия $domain → ${res.bestStrategy} (${res.bestLatencyMs} ms)")
                } else {
                    // DPI bypass failed (or only matched the already-failing strategy) for this domain:
                    // escalate the app to a real verified VPN server instead of looping on dead DPI.
                    if (pkg.isNotBlank()) {
                        val cooldownMs = if (SeedRules.isVideoCdnDomain(domain)) 30 * 60_000L else 15 * 60_000L
                        val reason = if (res.ok && res.bestStrategy == failedStrategy) {
                            "dpi-same-strategy-failed:$domain"
                        } else {
                            "dpi-failed:$domain"
                        }
                        scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DPI, reason = reason, amount = 0.40, cooldownMs = cooldownMs)
                        scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, reason = reason, amount = 0.40, cooldownMs = cooldownMs)
                        log("WARN", "TLS-стратегия для $domain не подошла — подбираю VPN для ${appLabels[pkg] ?: pkg}", pkg)
                        probeAndOptimizeApp(pkg, force = true, skipDirectAndDpi = true)
                        persist()
                    } else {
                        log("WARN", "TLS-стратегия для $domain не подошла")
                    }
                }
            } finally {
                autoTuningInFlight.remove(domain)
            }
        }
    }

    private fun triggerAppProbe(pkg: String, skipDirectAndDpi: Boolean = false) {
        val now = System.currentTimeMillis()
        val backoffUntil = failedProbeBackoffUntilMs[pkg] ?: 0L
        if (now < backoffUntil) return
        val last = lastActiveProbeMs[pkg] ?: 0L
        val cooldown = _settings.value.activeScanCooldownSec * 1000L
        if (now - last < cooldown / 4) return
        lastActiveProbeMs[pkg] = now
        scope.launch {
            probeAndOptimizeApp(pkg, skipDirectAndDpi = skipDirectAndDpi)
            persistSoon()
        }
    }

    /** 1-tap "Не грузит" button from notification or UI. */
    fun reportAppNotLoading(pkg: String = _lastActivePkg.value) {
        val target = pkg.ifBlank { log("INFO", "Сначала откройте нужное приложение"); return }
        report("жалоба", "Нажали «Не грузит», путь: ${appStates.value[target]?.currentRoute ?: "неизвестен"}", true)
        val manual = rules.value[target]?.mode
        if (manual != null && manual != AppRuleMode.AUTO) {
            scope.launch { probeAndOptimizeApp(target, force = true) }
            return
        }
        val state = appStates.value[target]
        val routeId = when (state?.currentRoute) {
            RouteKind.VPN -> state.currentServerKey ?: ScoreMatrix.ROUTE_DIRECT
            RouteKind.DPI_BYPASS -> ScoreMatrix.ROUTE_DPI
            else -> ScoreMatrix.ROUTE_DIRECT
        }
        val escalateToVpn = routeId == ScoreMatrix.ROUTE_DPI || routeId == ScoreMatrix.ROUTE_DIRECT
        scoreMatrix.penalize(target, routeId, reason = "manual-not-loading", amount = 0.35, cooldownMs = 15 * 60_000L)
        log("SWITCH", "Кнопка «Не грузит»: понижен маршрут $routeId для ${appLabels[target] ?: target}", target)
        scope.launch {
            probeAndOptimizeApp(target, force = true, skipDirectAndDpi = escalateToVpn)
            persist()
        }
    }

    suspend fun detectWhitelistMode(immediate: Boolean = false): NetworkMode {
        val cfg = _settings.value
        if (cfg.modeOverride != ModeOverride.AUTO) {
            val forced = whitelistDetector.currentMode(cfg.modeOverride)
            val label = if (cfg.modeOverride == ModeOverride.FORCE_WHITELIST) "Белые списки" else "Обычный"
            _wlCheckStatus.value = "Ручной режим: $label (для авто — выбери «Авто»)"
            applyNetworkMode(forced, "ручной режим: ${cfg.modeOverride}")
            return forced
        }

        if (immediate) {
            _wlCheckStatus.value = "Проверяю сеть (RU и зарубеж)..."
        }

        val startNetwork = networkId.value
        val (ruOk, globalOk) = coroutineScope {
            val ruJobs = cfg.ruProbeUrls.map { url ->
                async(probeDispatcher) {
                    backend.probeUrl(ProbeRequest(RouteKind.DIRECT, url = url, timeoutMs = 3500)).ok
                }
            }
            val globalJobs = cfg.globalProbeUrls.map { url ->
                async(probeDispatcher) {
                    backend.probeUrl(ProbeRequest(RouteKind.DIRECT, url = url, timeoutMs = 3500)).ok
                }
            }
            ruJobs.awaitAll().count { it } to globalJobs.awaitAll().count { it }
        }
        if (startNetwork != networkId.value || cfg.modeOverride != settings.value.modeOverride) return networkMode.value
        val sample = WhitelistDetector.MatrixSample(
            ruOkCount = ruOk,
            ruTotal = cfg.ruProbeUrls.size,
            globalOkCount = globalOk,
            globalTotal = cfg.globalProbeUrls.size
        )
        val res = whitelistDetector.evaluate(sample, cfg.modeOverride, immediate = immediate)
        // Always compare against _networkMode.value so detector and UI state can never drift apart.
        if (res.changed || _networkMode.value != res.mode) {
            applyNetworkMode(res.mode, res.reason)
            lastRoutineWlLogMs.set(System.currentTimeMillis())
        } else {
            val now = System.currentTimeMillis()
            val last = lastRoutineWlLogMs.get()
            if (immediate || now - last >= 30 * 60_000L) {
                lastRoutineWlLogMs.set(now)
                log("WL", "Проверка белых списков: ${res.reason}")
            }
        }
        val prefix = if (res.mode == NetworkMode.WHITELIST) "⚠ " else "✓ "
        _wlCheckStatus.value = prefix + res.reason
        return _networkMode.value
    }

    private fun applyNetworkMode(mode: NetworkMode, reason: String) {
        val prev = _networkMode.value
        _networkMode.value = mode
        if (prev != mode) {
            log("WL", "Режим сети: $prev → $mode ($reason)")
            report("режим", "$prev → $mode, ${diagnostics.clean(reason)}", false)
        }
        if (prev != mode) {
            health.reset()
            nextHuntMs = 0L
            scope.launch { checkSteady() }
        }
        syncRootNfqwsForMode(mode)
        refreshDefaultVpnKey()
        recomputeAppStates()
        syncTunConfig()
        if (prev != mode && mode == NetworkMode.WHITELIST) scope.launch { huntServers("включились белые списки") }
    }

    /** Real request through one server. Returns latency, or null when it does not work. */
    private fun probeServer(key: String, timeoutMs: Int = 4500): Timing? = probeServer(key, timeoutMs, waysTo(key))

    /** One that is in use through others is asked the way it works: a failure of the direct way says nothing about it. */
    private fun probeDirectly(key: String, timeoutMs: Int): Timing? {
        val inUse = key == scoreMatrix.steady || loadedServerCache.containsKey(key) && health.isLive(key) && health.isThrough(key)
        return if (inUse) probeServer(key, timeoutMs) else probeServer(key, timeoutMs, null as ServerEntry?)
    }

    private fun probeServer(key: String, timeoutMs: Int, via: ServerEntry?): Timing? = probeServer(key, timeoutMs, listOf(via))

    private fun probeServer(key: String, timeoutMs: Int, via: List<ServerEntry?>): Timing? {
        val inUse = loadedServerCache.containsKey(key)
        // It is in use another way: check aside, so that its connections do not break.
        val aside = loadedServerCache[key]?.let { it != via.map { way -> way?.key.orEmpty() } } == true &&
            (via.size == 1 || _servers.value.none { it.key == key && it.movable })
        val id = if (aside) "$key~" else key
        if (aside) {
            val srv = _servers.value.firstOrNull { it.key == key } ?: return null
            if (backend.upsertServer(id, outbound(srv, via)).isFailure) return null
        } else if (!ensureServerLoaded(key, via)) return null
        val res = backend.probeUrl(
            ProbeRequest(RouteKind.VPN, serverKey = id, url = HEALTH_URL, timeoutMs = timeoutMs)
        )
        if (aside) backend.removeServer(id)
        if (res.ok) {
            via.singleOrNull()?.let { health.touch(it.key) }
            if (!aside && !inUse && checkingAll && key != defaultVpnKey) unloadServer(key)
            return Timing(res.latencyMs.coerceAtLeast(1), res.rttMs)
        }
        // Hundreds of candidates are tried: do not keep dead ones loaded in the core.
        if (!aside && key != defaultVpnKey && !health.isLive(key)) unloadServer(key)
        return null
    }

    /** Several ways only make sense for a [ServerEntry.movable] server, the others take the first one. */
    private fun outbound(srv: ServerEntry, via: List<ServerEntry?>): String {
        fun read(s: ServerEntry) = kotlinx.serialization.json.Json.parseToJsonElement(s.outboundJson) as kotlinx.serialization.json.JsonObject
        if (srv.movable) {
            val ways = kotlinx.serialization.json.buildJsonArray {
                for (way in via) add(kotlinx.serialization.json.buildJsonObject {
                    put("key", kotlinx.serialization.json.JsonPrimitive(way?.key.orEmpty()))
                    if (way != null) put("outbound", read(way))
                })
            }
            return kotlinx.serialization.json.JsonObject(read(srv) + ("ways" to ways)).toString()
        }
        val way = via.firstOrNull() ?: return srv.outboundJson
        return kotlinx.serialization.json.JsonObject(read(srv) + ("via" to read(way))).toString()
    }

    @Volatile private var entryKey = ""

    /** A server that opens directly and can lead to others: over TCP, the engine cannot lead through Hysteria. */
    private fun entry(except: ServerEntry): ServerEntry? {
        val ways = health.live(_servers.value).filter { !it.udp && !health.isThrough(it.key) && it.address != except.address }
        return (ways.firstOrNull { it.key == entryKey } ?: ways.firstOrNull())?.also { entryKey = it.key }
    }

    /** null in the list is the direct way. Those in use stay while they work, so that nothing moves without need. */
    private fun waysTo(key: String): List<ServerEntry?> {
        val srv = _servers.value.firstOrNull { it.key == key } ?: return listOf(null)
        val through = health.isThrough(key)
        if (!srv.movable) return listOf(if (through) entry(srv) else null)
        val byKey = _servers.value.associateBy { it.key }
        val used = loadedServerCache[key].orEmpty().mapNotNull(byKey::get)
        val good = lastGood.filterKeys { it != STEADY && !it.startsWith(PROVEN) }.values.flatten().mapNotNull(byKey::get)
        val (silent, working) = (used + health.live(_servers.value).filter { !health.isThrough(it.key) } + good).partition { health.isDead(it.key) }
        // One that went silent stays the last: it may come back before anybody checks it. The core returns to the first
        // one as soon as it can, and a way over TCP is faster than one tunnel over UDP inside another.
        val entries = (working.sortedBy { it.movable } + silent)
            .filter { it.supported && (it.movable || !it.udp) && it.address != srv.address }
            .distinctBy { it.address }.take(WAYS)
        return if (through) entries + null else listOf(null) + entries
    }

    @Synchronized
    private fun unloadServer(key: String) {
        if (loadedServerCache.remove(key) != null && backend.isAvailable) backend.removeServer(key)
    }

    /** Looks for live servers for the current network; apps and DNS switch as soon as the first one is found. */
    private suspend fun huntServers(reason: String) {
        val now = System.currentTimeMillis()
        if (!vpnRunning.value || now < nextHuntMs || !hunting.compareAndSet(false, true)) return
        val netId = _networkId.value
        val mode = _networkMode.value
        try {
            if (netId == "net:unknown" || _servers.value.isEmpty()) return
            _huntStatus.value = "Ищу рабочий сервер..."
            log("WL", "Поиск рабочего сервера: $reason")
            val silent = health.live(_servers.value).isEmpty()
            val began = now
            val found = hunter.hunt(
                _servers.value, whitelist = mode == NetworkMode.WHITELIST,
                operator = operatorName, expired = refreshExpired(), first = lastGood[goodId()].orEmpty() + scoreMatrix.chosen,
                proven = lastGood[PROVEN + goodId()].orEmpty().toSet(),
                stillValid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value },
                onFirst = { useLiveServers() }
            )
            report("поиск", "$reason, найдено рабочих: $found за ${(System.currentTimeMillis() - began) / 1000} с" + if (silent) ", до этого не работал ни один" else "", found == 0)
            if (netId != _networkId.value || mode != _networkMode.value) return
            // A bridge must be at hand before it is needed.
            val all = _servers.value
            if (all.any { ServerTag.BRIDGE in it.tags } && health.live(all).none { ServerTag.BRIDGE in it.tags }) {
                if (found > 0) useLiveServers()
                hunter.hunt(all.filter { ServerTag.BRIDGE in it.tags }, whitelist = mode == NetworkMode.WHITELIST, enough = 2,
                    operator = operatorName, expired = scoreMatrix.expired,
                    stillValid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value },
                    onFirst = { if (found == 0) useLiveServers() })
            }
            // And a server that goes the other way, UDP or TCP: see [ServerHealth.standby].
            val ways = health.live(all).filter { !health.isThrough(it.key) }.map { it.udp }.distinct()
            if (ways.size == 1 && all.any { it.supported && it.udp != ways[0] }) {
                useLiveServers()
                hunter.hunt(all.filter { it.udp != ways[0] }, whitelist = mode == NetworkMode.WHITELIST, enough = 2, limit = 20,
                    operator = operatorName, expired = scoreMatrix.expired,
                    stillValid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value })
            }
            val valid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value }
            if (!valid()) return
            // Only Russian exits open directly: they lead to a foreign one, otherwise what is blocked in Russia stays blocked.
            val live = health.live(all)
            if (live.isNotEmpty() && live.all(ServerHealth::isDomesticExit)) {
                val abroad = ServerHealth.checkOrder(all.filter { !ServerHealth.isDomesticExit(it) }, false, operatorName, scoreMatrix.expired) { false }
                hunter.through(abroad.take(40), enough = 2, stillValid = valid) { throughEntry(it) }
            }
            if (scoreMatrix.chosen.isNotBlank() && !health.isLive(scoreMatrix.chosen)) checkServer(scoreMatrix.chosen)
            if (!valid()) return
            useLiveServers()
            health.live(all).filter { !health.isThrough(it.key) }.take(8).map { it.key }.takeIf { it.isNotEmpty() }?.let { lastGood[goodId()] = it; persistSoon() }
            val took = (System.currentTimeMillis() - now) / 1000
            log(if (found > 0) "SWITCH" else "WARN", "Рабочих серверов: $found, поиск занял $took с")
            findSteady()
            // Nothing works: retry soon, but do not hammer the network and battery.
            nextHuntMs = System.currentTimeMillis() + if (found > 0) 20_000L else 60_000L
            refreshSilentSubscriptions()
            if (found > 0 && !health.isLive(scoreMatrix.chosen)) scope.launch { findFastest() }
        } finally {
            _huntStatus.value = ""
            hunting.set(false)
            // The network changed under us, results were dropped: start over for the new one.
            if (vpnRunning.value && (netId != _networkId.value || mode != _networkMode.value)) {
                scope.launch { huntServers("сеть изменилась") }
            }
        }
    }

    private var steadyAtMs = 0L

    /**
     * Connections through Hysteria and WireGuard do not depend on the address they come from. Such a server stays the
     * exit while the ways to it change: directly, through one server or another. Applications notice nothing.
     */
    private suspend fun findSteady() {
        val now = System.currentTimeMillis()
        if (!vpnRunning.value || health.isLive(scoreMatrix.steady) || now - steadyAtMs < STEADY_EVERY_MS) return
        steadyAtMs = now
        checkSteady()
        if (health.isLive(scoreMatrix.steady)) return
        val netId = _networkId.value
        val expired = refreshExpired()
        val known = lastGood[STEADY].orEmpty()
        val all = ServerHealth.checkOrder(_servers.value.filter { it.movable && !ServerHealth.isDomesticExit(it) }, false, operatorName, expired) { false }
            .filter { it.supported && it.subscriptionId !in expired }.distinctBy { it.address }
            .sortedByDescending { it.key in known }
        if (all.isEmpty()) return
        val valid = { vpnRunning.value && netId == _networkId.value }
        val found = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val withQuic = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val wantsQuic = _settings.value.quicEnabled
        for (part in all.take(STEADY_LOOK).chunked(6)) {
            if (!valid()) return
            coroutineScope {
                part.map { s ->
                    launch(Dispatchers.IO) {
                        val timing = checkMovable(s) ?: return@launch
                        if (wantsQuic && backend.passesQuic(s.key)) withQuic += s.key
                        found[s.key] = timing.openMs
                    }
                }
            }
            if (found.size >= 4 && (!wantsQuic || withQuic.isNotEmpty())) break
        }
        val best = found.minByOrNull { health.cost(it.key, it.value) + if (it.key in withQuic) 0 else QUIC_WORTH_MS }
        if (best == null) {
            log("WL", "Выход, который не рвёт соединения, не найден: не ответил ни один из ${minOf(all.size, STEADY_LOOK)}")
            return
        }
        val usual = health.live(_servers.value).firstOrNull { !it.movable }?.let { health.cost(it.key) } ?: Long.MAX_VALUE / 4
        val spare = found.minus(best.key).minByOrNull { health.cost(it.key, it.value) }?.key
        found.keys.filter { it != best.key && it != spare && it != defaultVpnKey }.forEach(::unloadServer)
        if (!valid()) return
        if (health.cost(best.key, best.value) > usual * 2 + 200) {
            // Not looked for again at once: a search asks a dozen servers.
            steadyAtMs = System.currentTimeMillis() + 60 * 60_000L
            log("WL", "Выход, который не рвёт соединения, слишком медленный: ${health.cost(best.key, best.value)} мс против $usual")
            return
        }
        scoreMatrix.steady = best.key
        lastGood[STEADY] = (found.entries.sortedBy { it.value }.map { it.key } + known).distinct().take(8)
        persistSoon()
        useLiveServers()
        val way = backend.wayOf(best.key)
        log("SWITCH", "Выход, который не рвёт соединения: сайт открывается за ${best.value} мс" + (if (way.isNullOrEmpty()) "" else ", через другой сервер") +
            if (best.key in withQuic) ", QUIC проходит" else "")
    }

    /** By any of its ways. */
    private fun checkMovable(s: ServerEntry): Timing? {
        // The first request also looks for a way and greets the server, all the next ones do not.
        val timing = probeServer(s.key, 7000)?.let { probeServer(s.key, 4500) }
        if (timing == null) health.fail(s.key)
        else health.ok(s.key, timing.openMs, timing.pingMs, through = !backend.wayOf(s.key).isNullOrEmpty())
        return timing
    }

    /** After a change of the network: usually it is alive, and nothing has to be changed at all. */
    private fun checkSteady() {
        val srv = _servers.value.firstOrNull { it.key == scoreMatrix.steady } ?: return
        if (vpnRunning.value && checkMovable(srv) != null) useLiveServers()
    }

    @Volatile private var awake = true

    /** The screen went on or off. */
    fun setAwake(on: Boolean) {
        if (awake == on) return
        awake = on
        if (_servers.value.any { it.key == defaultVpnKey && it.movable }) scope.launch { syncTunConfig() }
    }

    private val fastestAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Once per network in several hours: the first live server is found in seconds, the nearest one takes a full look. */
    private suspend fun findFastest() {
        val id = goodId()
        val now = System.currentTimeMillis()
        if (!vpnRunning.value || now - (fastestAt[id] ?: 0L) < FASTEST_EVERY_MS || !hunting.compareAndSet(false, true)) return
        val netId = _networkId.value
        val mode = _networkMode.value
        try {
            val valid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value }
            val before = health.latency(defaultVpnKey)
            val expired = refreshExpired()
            val best = hunter.findFastest(_servers.value.filter { it.subscriptionId !in expired }, valid) ?: return
            fastestAt[id] = now
            useLiveServers()
            lastGood[id] = health.live(_servers.value).filter { !health.isThrough(it.key) }.take(8).map { it.key }
            persistSoon()
            log("SWITCH", "Самый быстрый сервер: ${best.label}, сайт открывается за ${health.latency(best.key)} мс" +
                (before?.let { " (было $it)" } ?: "") + ", пинг ${health.ping(best.key) ?: "—"} мс")
        } finally {
            hunting.set(false)
        }
        measureSpeeds()
    }

    @Volatile private var speedAfterMs = 0L
    private val measuring = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * Who answers first is not always who downloads fastest, and video needs the second. A few of the best are measured,
     * once in several hours for a network, and only while the user downloads nothing.
     */
    private suspend fun measureSpeeds(known: Int = 3, atMost: Int = 5) {
        val now = System.currentTimeMillis()
        if (!vpnRunning.value || scoreMatrix.chosen.isNotBlank() || now < speedAfterMs || hunting.get() || !measuring.compareAndSet(false, true)) return
        speedAfterMs = now + 5 * 60_000L
        try {
            val netId = _networkId.value
            val quick = health.live(_servers.value).filter { !ServerHealth.isDomesticExit(it) && !health.isThrough(it.key) }
                .sortedBy { health.latency(it.key) ?: Long.MAX_VALUE }
            val steady = quick.filter { it.key == scoreMatrix.steady }
            val list = (steady + quick.filter { it.key == defaultVpnKey } + quick).distinctBy { it.address }.take(atMost).filter { health.speed(it.key) == null }
            // A few [known] are enough to choose from until they get old, but the exit in use must be among them.
            if (list.isEmpty() || quick.count { health.speed(it.key) != null } >= known && steady.none { it in list }) return
            val words = ArrayList<String>()
            val speeds = ArrayList<Int>()
            for (s in list) {
                val wasLoaded = loadedServerCache.containsKey(s.key)
                if (!ensureServerLoaded(s.key)) continue
                val kbps = backend.measureSpeed(s.key)
                if (!wasLoaded && s.key != defaultVpnKey && s.key != scoreMatrix.steady) unloadServer(s.key)
                if (!vpnRunning.value || netId != _networkId.value) return
                if (kbps == null) {
                    log("INFO", "Скорость измерю позже: сейчас идёт загрузка")
                    break
                }
                health.measured(s.key, kbps)
                speeds += kbps
                words += s.label + if (kbps > 0) " ${ServerHealth.speedWords(kbps)}" else " нет"
            }
            if (words.isEmpty()) return
            log("SWITCH", "Скорость серверов: ${words.joinToString(", ")}")
            report("скорость", "Серверы, Мбит/с: " + speeds.joinToString(", ") { "%.1f".format(java.util.Locale.ROOT, it / 1000.0) }, false)
            // Unbroken connections are worth something, but not a download many times slower.
            val kept = health.cost(scoreMatrix.steady)
            val best = quick.filter { it.key != scoreMatrix.steady }.mapNotNull { health.cost(it.key) }.minOrNull()
            if (kept != null && best != null && kept > best * 2 + 200) {
                log("SWITCH", "Выход, который не рвёт соединения, качает слишком медленно, беру быстрый сервер")
                scoreMatrix.steady = ""
                steadyAtMs = System.currentTimeMillis() + 60 * 60_000L
            }
            useLiveServers()
        } finally {
            measuring.set(false)
        }
    }

    /** A small public page: directly, and when this network does not let there, through a server. */
    fun fetchText(url: String): String? {
        val direct = if (_networkMode.value == NetworkMode.WHITELIST && vpnRunning.value) null else runCatching {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "Shield-AI")
                if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
        if (direct != null || !vpnRunning.value || !backend.isAvailable || defaultVpnKey.isBlank()) return direct
        return backend.probeUrl(
            ProbeRequest(
                mode = RouteKind.VPN, serverKey = defaultVpnKey, url = url, timeoutMs = 12_000,
                readBody = true, maxBytes = 512 * 1024, headers = mapOf("User-Agent" to "Shield-AI")
            )
        ).takeIf { it.ok }?.bodySnippet
    }

    /** The last result of every server in this network, see [ServerHealth.results]. */
    fun serverResults(): Map<String, ServerHealth.Result> = health.results()

    private fun throughEntry(s: ServerEntry): Timing? = entry(s)?.let { probeServer(s.key, 6000, it) }

    /** By turns through a few servers of different addresses, except the first one, which has been tried. */
    private fun throughOthers(s: ServerEntry): Timing? =
        health.live(_servers.value).asSequence().filter { !it.udp && !health.isThrough(it.key) && it.address != s.address && it.key != entryKey }
            .distinctBy { it.address }.take(ENTRIES - 1).firstNotNullOfOrNull { probeServer(s.key, 5000, it) }

    /** [through] - the rest are being tried through a server that works. */
    data class Check(val done: Int, val total: Int, val through: Boolean)

    /** The full check, null when it is not running. */
    private val _checked = MutableStateFlow<Check?>(null)
    val checked: StateFlow<Check?> = _checked.asStateFlow()
    @Volatile private var checkJob: Job? = null
    /** While the full check runs, a server loaded only for it leaves the core at once: hundreds would keep their connections open. */
    @Volatile private var checkingAll = false
    @Volatile private var checkIsQuiet = false

    /** Checks all servers in this network, or stops the check that is running. */
    @Synchronized
    fun checkAllServers() {
        val running = checkJob?.takeIf { it.isActive }
        running?.cancel()
        if (running != null && !checkIsQuiet || !vpnRunning.value) return
        startCheck(quiet = false, after = running)
    }

    /**
     * The same without being asked, twice a day in every network: the more servers are known to work, the better the
     * choice and the more spares. Slowly, so that nobody notices.
     */
    @Synchronized
    private fun checkAllQuietly() {
        if (checkJob?.isActive == true || hunting.get() || System.currentTimeMillis() - (checkedAt[goodId()] ?: 0L) < CHECK_EVERY_MS) return
        if (vpnRunning.value && canCheckAll()) startCheck(quiet = true, after = null)
    }

    private fun startCheck(quiet: Boolean, after: Job?) {
        checkIsQuiet = quiet
        checkJob = scope.launch {
            after?.join()
            val netId = _networkId.value
            val mode = _networkMode.value
            // Likely ones first: a check that is stopped halfway has already been useful.
            val all = ServerHealth.checkOrder(_servers.value, mode == NetworkMode.WHITELIST, operatorName) { false }
            val valid = { vpnRunning.value && netId == _networkId.value && mode == _networkMode.value && isActive }
            if (!quiet) _checked.value = Check(0, all.size, false)
            val count = { n: Int -> _checked.update { it?.copy(done = it.done + n) } }
            checkingAll = true
            var complete = false
            try {
                hunter.checkAll(all, valid, if (quiet) QUIET_AT_ONCE else ServerHunter.ALL_BATCH, count)
                // This network does not let to the rest: try them through one that works.
                val rest = all.filter { !health.isLive(it.key) }
                if (rest.size < all.size && valid()) {
                    val atOnce = if (quiet) QUIET_AT_ONCE else ServerHunter.THROUGH_BATCH
                    if (!quiet) _checked.value = Check(0, rest.size, true)
                    hunter.through(rest, stillValid = valid, atOnce = atOnce, onDone = count) { throughEntry(it) }
                    val silent = rest.filter { !health.isLive(it.key) }
                    if (!quiet && valid()) _checked.value = Check(0, silent.size, true)
                    if (valid()) hunter.through(silent, stillValid = valid, atOnce = atOnce, onDone = count) { throughOthers(it) }
                }
                complete = valid()
            } finally {
                checkingAll = false
                if (vpnRunning.value && netId == _networkId.value) {
                    val works = health.live(all)
                    report("серверы", "Проверено ${all.size}: работают ${works.size}, через мосты ${works.count { health.isThrough(it.key) }}" + if (complete) "" else ", проверка прервана", works.isEmpty())
                    log("INFO", "Проверка ${all.size} серверов: работают ${works.size}, из них через другой сервер ${works.count { health.isThrough(it.key) }}" +
                        works.groupingBy { SubscriptionParser.kindName(it) }.eachCount().entries.sortedByDescending { it.value }
                            .joinToString("") { "; ${it.key}: ${it.value}" })
                    if (complete && works.isNotEmpty()) {
                        checkedAt[goodId()] = System.currentTimeMillis()
                        // Every address before the second server of any of them.
                        lastGood[PROVEN + goodId()] = (works.distinctBy { it.address } + works).distinct().take(PROVEN_KEPT).map { it.key }
                        persistSoon()
                        speedAfterMs = 0L
                        scope.launch { measureSpeeds(known = 6, atMost = 8) }
                    }
                    useLiveServers()
                }
                _checked.value = null
            }
        }
    }

    fun checkServer(key: String) {
        val srv = _servers.value.firstOrNull { it.key == key && it.supported } ?: return
        if (srv.movable) {
            checkMovable(srv)
            return
        }
        val direct = probeServer(key, 5500, null as ServerEntry?)
        val timing = direct ?: throughEntry(srv)
        if (timing == null) health.fail(key) else health.ok(key, timing.openMs, timing.pingMs, through = direct == null)
    }

    /** Everything goes through this server while it works; "" returns the choice to the application. */
    fun chooseServer(key: String) {
        updateSettings { it.copy(chosenServer = key) }
        scoreMatrix.chosen = key
        if (!vpnRunning.value) return
        if (key.isNotBlank()) {
            checkServer(key)
            val label = _servers.value.firstOrNull { it.key == key }?.label.orEmpty()
            log("SWITCH", if (health.isLive(key)) "Выбран вами: $label" else "$label сейчас не отвечает, пока работает другой сервер")
        }
        useLiveServers()
    }

    /** The server chosen by the user did not answer: look at it again from time to time. */
    private fun reviveChosen() {
        val key = scoreMatrix.chosen
        if (key.isBlank() || health.isLive(key) || health.isDead(key)) return
        checkServer(key)
        if (health.isLive(key)) useLiveServers()
    }

    private fun goodId() = "${_networkId.value.substringBefore(':')}|$operatorName|${_networkMode.value}"

    private fun refreshExpired(): Set<String> =
        _subscriptions.value.filter { it.ended() || !it.enabled }.mapTo(HashSet()) { it.id }.also { scoreMatrix.expired = it }

    private fun useLiveServers() {
        failedProbeBackoffUntilMs.clear()
        refreshDefaultVpnKey()
        recomputeAppStates()
        syncTunConfig()
    }

    private val siteFailures = setOf("blackhole", "timeout", "rst", "connect_fail", "tls_fail")

    private fun noteSite(ev: TelemetryEvent, now: Long) {
        if (ev.proto == "udp" || ev.dstPort != 443 || ev.domain.isBlank() || !ev.route.startsWith("VPN:")) return
        val ok = ev.outcome == "open" || (ev.outcome == "ok" || ev.outcome == "tls_ok") && ev.rxBytes > 0
        if (!ok && ev.outcome !in siteFailures) return
        val mode = _rules.value[ev.pkg]?.mode
        if (mode != null && mode != AppRuleMode.AUTO && mode != AppRuleMode.FORCE_VPN_AUTO) return
        if (routePlanner.sites.note(ev.domain, ok, now)) scope.launch { findSiteServer(ev.domain, ev.route.removePrefix("VPN:")) }
    }

    /** The site did not open through [failed], while the server works: asks other live servers for this very site. */
    private suspend fun findSiteServer(domain: String, failed: String) {
        if (!vpnRunning.value) return
        val netId = _networkId.value
        fun ask(key: String): Long? {
            if (!ensureServerLoaded(key)) return null
            val res = backend.probeUrl(ProbeRequest(RouteKind.VPN, serverKey = key, url = "https://$domain/", timeoutMs = 5000))
            return if (res.statusCode > 0) res.latencyMs.coerceAtLeast(1) else null
        }
        routePlanner.sites.forget(domain)
        // It opens by now, or the server itself is silent: that is not about the site.
        if (ask(failed) != null || probeServer(failed) == null) return
        val others = health.live(_servers.value).filter { it.key != failed }.distinctBy { it.address }.take(12)
        for (group in others.chunked(4)) {
            val found = coroutineScope { group.map { s -> async(Dispatchers.IO) { ask(s.key)?.let { s to it } } }.awaitAll() }.filterNotNull()
            val (server, ms) = found.minByOrNull { it.second } ?: continue
            if (!vpnRunning.value || netId != _networkId.value) return
            routePlanner.sites.choose(domain, server.key, System.currentTimeMillis())
            log("SWITCH", "$domain не открывался через общий сервер, для него выбран ${server.label} ($ms мс)")
            return
        }
        log("WARN", "$domain не открывается ни через один из ${others.size} рабочих серверов")
    }

    /** Failures seen by real traffic of any app. They cost nothing and work with the screen off too. */
    private fun noteVpnOutcome(ev: TelemetryEvent, now: Long) {
        if (!ev.route.startsWith("VPN:")) return
        val key = ev.route.removePrefix("VPN:")
        if (ev.outcome == "way") {
            // The way to a server went silent, its connections have already moved to another one.
            scope.launch {
                health.fail(key)
                health.touch(ev.error)
                log("SWITCH", "Путь к серверу замолчал, соединения перешли на запасной")
                report("сервер", "Путь к серверу замолчал, соединения перешли на запасной", false)
                useLiveServers()
            }
            return
        }
        if (ev.outcome == "dead") {
            scope.launch { replaceServer(key, ev.error) }
            return
        }
        val trigger = synchronized(vpnFailures) {
            when {
                ev.outcome == "open" || ev.outcome == "ok" && ev.rxBytes > 0 -> { vpnFailures.remove(key); false }
                // Open connections got no answer for seconds: check the server at once.
                ev.outcome == "stall" -> true
                ev.proto == "udp" || ev.outcome == "ok" -> false
                else -> {
                    val times = vpnFailures.getOrPut(key) { java.util.ArrayDeque() }
                    times.addLast(now)
                    while (times.isNotEmpty() && now - times.first() > 15_000L) times.removeFirst()
                    (times.size >= 2).also { if (it) vpnFailures.remove(key) }
                }
            }
        }
        if (!trigger) return
        if (key == defaultVpnKey) scope.launch { checkDefaultServer(suspicious = true) }
        else if (health.isLive(key)) scope.launch {
            if (probeServer(key) == null) { markDead(key); useLiveServers() }
        }
    }

    /** The core has checked both and has already moved everything to the spare; the choice only has to follow. */
    private fun replaceServer(key: String, spare: String) {
        health.fail(key)
        health.touch(spare)
        unloadBehind(key)
        if (key == defaultVpnKey) {
            preferred = spare
            log("SWITCH", "Сервер замолчал, включён запасной")
            report("сервер", "Сервер замолчал, включён запасной", false)
        }
        useLiveServers()
        if (key == scoreMatrix.steady) reviveSteady()
    }

    private val reviving = java.util.concurrent.atomic.AtomicBoolean()

    /** It may only have been late with a change of its way: looked at again in seconds, not in minutes. */
    private fun reviveSteady() {
        if (!reviving.compareAndSet(false, true)) return
        scope.launch {
            try {
                for (wait in REVIVE_AFTER_MS) {
                    delay(wait)
                    checkSteady()
                    if (!vpnRunning.value || health.isLive(scoreMatrix.steady)) return@launch
                }
                steadyAtMs = 0L
                findSteady()
            } finally {
                reviving.set(false)
            }
        }
    }

    /** Servers behind this one need another way. Those with several ways have already moved. */
    private fun unloadBehind(key: String) = loadedServerCache.filterValues { it == listOf(key) }.keys.forEach(::unloadServer)

    private fun markDead(key: String) {
        health.fail(key)
        unloadBehind(key)
        droppedKeys.add(key) // the core closes its connections, applications reconnect through a live server
    }

    /**
     * DNS goes through the default server, so a dead one means no internet at all. Real traffic proves that it
     * works for free; a separate check is made only when there was no traffic or something went wrong.
     */
    suspend fun checkDefaultServer(suspicious: Boolean = false) {
        if (!vpnRunning.value || hunting.get() || _networkId.value == "net:unknown") return
        if (!checkingDefault.compareAndSet(false, true)) return
        var reason: String? = null
        try {
            val key = defaultVpnKey
            val now = System.currentTimeMillis()
            val traffic = if (key.isBlank()) null else backend.lastAnswerMs(key)
            if (!suspicious && health.isLive(key) && health.standby(_servers.value, key).isNotEmpty() &&
                (traffic != null && traffic < IDLE_CHECK_MS || now - lastDefaultProbeMs < IDLE_CHECK_MS)
            ) {
                refreshStandby(key)
                reviveChosen()
                findSteady()
                scope.launch { measureSpeeds(); checkAllQuietly() }
                return
            }
            lastDefaultProbeMs = now
            val wait = if (suspicious) 2500 else 4500
            // Open connections already hang on a suspicious server: a spare that answers at the same moment proves
            // that the network is fine, and no second attempt is needed.
            val first = health.standby(_servers.value, key).firstOrNull()?.takeIf { suspicious && key.isNotBlank() }
            var spareAlive = false
            val ms = when {
                key.isBlank() -> null
                first == null -> probeServer(key, wait) ?: probeServer(key, wait)
                else -> coroutineScope {
                    val other = async(Dispatchers.IO) { probeServer(first.key, wait) }
                    probeServer(key, wait) ?: run {
                        spareAlive = other.await()?.also { health.ok(first.key, it.openMs, it.pingMs) } != null
                        if (spareAlive) null else probeServer(key, wait)
                    }
                }
            }
            if (ms != null) {
                health.ok(key, ms.openMs, ms.pingMs)
            } else {
                if (key.isNotBlank()) markDead(key)
                if (key.isNotBlank() && key == scoreMatrix.steady) reviveSteady()
                // Check a spare before switching to it, so that one dead server is not replaced with another.
                val spare = health.standby(_servers.value, key, count = 4)
                for (s in spare) {
                    val known = health.latency(s.key)?.takeIf { spareAlive && s.key == first?.key }
                    val lat = known ?: probeServer(s.key)?.also { health.ok(s.key, it.openMs, it.pingMs) }?.openMs
                    if (lat == null) { markDead(s.key); continue }
                    val kind = if (ServerTag.BRIDGE in s.tags) "мост" else "запасной сервер"
                    log("SWITCH", "Сервер перестал отвечать, включён $kind ($lat мс)")
                    report("сервер", "Сервер перестал отвечать, включён $kind, ответ за $lat мс", false)
                    preferred = s.key
                    break
                }
                useLiveServers()
            }
            if (health.standby(_servers.value, defaultVpnKey).isEmpty() || !health.isLive(defaultVpnKey)) {
                reason = if (ms == null) "сервер не отвечает" else "нет запасного"
            }
        } finally {
            checkingDefault.set(false)
        }
        if (reason != null) huntServers(reason)
    }

    /** Re-checks at most one spare per call, and only when its last check is getting old. */
    private fun refreshStandby(current: String) {
        val old = health.standby(_servers.value, current).firstOrNull { health.age(it.key) > STANDBY_CHECK_MS } ?: return
        val lat = probeServer(old.key)
        if (lat != null) health.ok(old.key, lat.openMs, lat.pingMs) else { markDead(old.key); useLiveServers() }
    }

    /** Coalesces frequent saves: the state is large and is encrypted in full every time. */
    private fun persistSoon() {
        if (persistJob?.isActive == true) return
        persistJob = scope.launch {
            delay(15_000L)
            persist()
        }
    }

    private fun syncRootNfqwsForMode(mode: NetworkMode) {
        val cfg = _settings.value
        if (mode == NetworkMode.WHITELIST || !cfg.rootNfqwsEnabled) {
            if (rootNfqws.isRunning) {
                rootNfqws.stop()
                log("DPI", "Root nfqws поставлен на паузу (режим WL)")
            }
            return
        }
        if (vpnRunning.value && cfg.rootNfqwsEnabled && _rootAvailable.value && !rootNfqws.isRunning) {
            val res = rootNfqws.start(cfg.nfqwsBinaryPath, cfg.nfqwsExtraPortsUdp)
            if (res.isSuccess) {
                log("DPI", "Root nfqws запущен (${cfg.nfqwsExtraPortsUdp})")
            } else {
                log("ERROR", "Root nfqws не запустился: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    /** Tests and picks the best working route/server specifically for one app. */
    suspend fun probeAndOptimizeApp(pkg: String, force: Boolean = false, skipDirectAndDpi: Boolean = false) =
        kotlinx.coroutines.withContext(probeDispatcher) { probeApp(pkg, force, skipDirectAndDpi) }

    private fun probeApp(pkg: String, force: Boolean, skipDirectAndDpi: Boolean) {
        val currentRule = _rules.value[pkg]
        val srvs = _servers.value.filter {
            it.supported && (currentRule?.mode != AppRuleMode.PIN_SERVER || it.key == currentRule.pinnedServerKey)
        }
        val mode = _networkMode.value
        val netId = _networkId.value
        val rule = _rules.value[pkg]
        val prevDomains = appStates.value[pkg]?.recentDomains.orEmpty()
        val probes = SeedRules.defaultProbesForPackage(pkg, prevDomains)
        val probe = probes.first()
        val label = appLabels[pkg] ?: pkg

        if (rule?.mode == AppRuleMode.BLOCK) return

        val directBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT) && rule?.mode != AppRuleMode.FORCE_DIRECT
        val dpiBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI) && rule?.mode != AppRuleMode.FORCE_DPI
        val profile = SeedRules.classifyPackage(pkg)
        val isGeoSensitive = profile == SeedRules.AppProfile.GEO_SENSITIVE
        val isDynamicProbe = probe.url != "https://connectivitycheck.gstatic.com/generate_204" &&
            profile == SeedRules.AppProfile.GENERAL
        val preferGeminiTag = pkg.lowercase().contains("bard") || pkg.lowercase().contains("gemini")

        // Step 1: Test DIRECT (skip when escalating straight to VPN, benched, or for geo-sensitive apps)
        // With whitelists on, a foreign app cannot work directly: do not waste seconds on a certain timeout.
        val directHopeless = mode == NetworkMode.WHITELIST && profile != SeedRules.AppProfile.RU_DIRECT &&
            rule?.mode != AppRuleMode.FORCE_DIRECT
        if (!directHopeless && (!skipDirectAndDpi || rule?.mode == AppRuleMode.FORCE_DIRECT) && !directBenched && (rule?.mode == AppRuleMode.FORCE_DIRECT ||
            (rule?.mode != AppRuleMode.FORCE_VPN_AUTO && rule?.mode != AppRuleMode.PIN_SERVER && !isGeoSensitive))
        ) {
            val directRes = backend.probeUrl(
                ProbeRequest(RouteKind.DIRECT, url = probe.url, timeoutMs = 4000, readBody = probe.readBody)
            )
            if (directRes.ok) {
                scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DIRECT, amount = 0.20, latencyMs = directRes.latencyMs)
                updateAppRuntime(pkg, RouteKind.DIRECT, null, null, true, "DIRECT ok (${directRes.latencyMs} ms)")
                log("INFO", "$label: работает DIRECT (${directRes.latencyMs} ms)", pkg)
                return
            } else if (directRes.regionBlocked) {
                scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, "region-blocked", 0.40)
            } else if (!staysDirect(pkg, "")) {
                scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, directRes.error.ifBlank { "HTTP ${directRes.statusCode}" }, 0.22)
            }
        }

        if (rule?.mode == AppRuleMode.FORCE_DIRECT) {
            updateAppRuntime(pkg, RouteKind.DIRECT, null, null, false, "Прямой маршрут недоступен")
            return
        }

        // Step 2: Test DPI_BYPASS in NORMAL mode only.
        // Never run DPI_BYPASS for GEO_SENSITIVE apps (e.g. Gemini returns HTTP 200 HTML even from RU IP, then fails chat with 1060!).
        if (!skipDirectAndDpi && !dpiBenched && !isGeoSensitive && mode == NetworkMode.NORMAL &&
            rule?.mode != AppRuleMode.FORCE_VPN_AUTO && rule?.mode != AppRuleMode.PIN_SERVER
        ) {
            val dom = extractHost(probe.url)
            val strat = dpiStrategies.getStrategy(netId, dom)?.strategy ?: "oob-midsld"
            val dpiRes = backend.probeUrl(
                ProbeRequest(RouteKind.DPI_BYPASS, strategy = strat, url = probe.url, timeoutMs = 4500, readBody = probe.readBody)
            )
            if (dpiRes.ok) {
                scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DPI, amount = 0.22, latencyMs = dpiRes.latencyMs)
                updateAppRuntime(pkg, RouteKind.DPI_BYPASS, null, strat, true, "DPI ($strat) ok (${dpiRes.latencyMs} ms)")
                log("DPI", "$label: работает DPI $strat (${dpiRes.latencyMs} ms)", pkg)
                return
            } else if (dom.isNotBlank() && (force || SeedRules.isDpiDomain(dom))) {
                val tuned = backend.autoTuneDpi(netId, dom, 443, 3500)
                if (tuned.ok && tuned.bestStrategy.isNotBlank()) {
                    dpiStrategies.save(netId, dom, tuned.bestStrategy, tuned.bestLatencyMs, ok = true)
                    backend.setDpiStrategy(netId, dom, tuned.bestStrategy)
                    _dpiList.value = dpiStrategies.allRecords()
                    scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DPI, amount = 0.25, latencyMs = tuned.bestLatencyMs)
                    updateAppRuntime(pkg, RouteKind.DPI_BYPASS, null, tuned.bestStrategy, true, "DPI автоподбор: ${tuned.bestStrategy}")
                    log("DPI", "$label: автоподбор $dom → ${tuned.bestStrategy} (${tuned.bestLatencyMs} ms)", pkg)
                    return
                }
            }
            scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DPI, dpiRes.error.ifBlank { "dpi-fail" }, 0.25)
        }

        // Step 3: Probe top VPN candidates tailored to this app and network mode.
        val maxAttempts = if (isGeoSensitive || profile == SeedRules.AppProfile.DPI_PREFERRED) 6 else 4
        val tried = mutableSetOf<String>()
        for (attempt in 0 until minOf(maxAttempts, srvs.size)) {
            val candidate = scoreMatrix.bestServer(
                pkg = pkg,
                candidates = srvs,
                whitelistMode = mode == NetworkMode.WHITELIST,
                excludeKeys = tried,
                ignoreCooldown = attempt >= 3,
                preferGeminiTag = preferGeminiTag
            ) ?: break
            tried += candidate.key
            if (!ensureServerLoaded(candidate.key)) {
                scoreMatrix.penalize(pkg, candidate.key, "xray-load-failed", 0.30)
                continue
            }
            // For geo-sensitive apps (Gemini/ChatGPT/Claude/etc.), verify exit country isn't blocked (RU/BY/etc.),
            // because gemini.google.com/app returns HTTP 200 HTML even from RU IPs before failing chat with 1060.
            var exitLoc = ""
            if (isGeoSensitive && (preferGeminiTag || probe.checkGeoBlock)) {
                val traceRes = backend.probeUrl(
                    ProbeRequest(
                        mode = RouteKind.VPN,
                        serverKey = candidate.key,
                        url = "https://1.1.1.1/cdn-cgi/trace",
                        timeoutMs = 5000,
                        readBody = true
                    )
                )
                if (!traceRes.ok) {
                    scoreMatrix.penalize(pkg, candidate.key, traceRes.error.ifBlank { "trace-fail" }, 0.22)
                    continue
                }
                exitLoc = Regex("(?m)^loc=([A-Z]{2})").find(traceRes.bodySnippet)?.groupValues?.get(1).orEmpty()
                if (exitLoc in setOf("RU", "BY", "CN", "IR", "KP", "SY", "CU")) {
                    scoreMatrix.penalize(pkg, candidate.key, "region-block:$exitLoc", 0.45)
                    log("WARN", "$label: ${candidate.label} не подходит по региону ($exitLoc), пробую другой", pkg)
                    continue
                }
            }
            val vpnRes = backend.probeUrl(
                ProbeRequest(
                    mode = RouteKind.VPN,
                    serverKey = candidate.key,
                    url = probe.url,
                    timeoutMs = 6000,
                    readBody = probe.readBody
                )
            )
            if (vpnRes.ok) {
                failedProbeBackoffUntilMs.remove(pkg)
                scoreMatrix.reward(
                    pkg, candidate.key,
                    amount = 0.22,
                    latencyMs = vpnRes.latencyMs,
                    whitelistVerified = mode == NetworkMode.WHITELIST
                )
                val locTag = if (exitLoc.isNotBlank()) " · $exitLoc" else ""
                updateAppRuntime(pkg, RouteKind.VPN, candidate.key, null, true, "${candidate.label} (${vpnRes.latencyMs} ms$locTag)")
                log("SWITCH", "$label → ${candidate.label} (${vpnRes.latencyMs} ms$locTag)", pkg)
                refreshDefaultVpnKey()
                syncTunConfig()
                return
            } else {
                // Prevent burning all 159 VPN servers when a GENERAL app's custom recentDomain
                // doesn't respond to HTTP GET / (e.g. IoT/push socket).
                if (isDynamicProbe) {
                    val refRes = backend.probeUrl(
                        ProbeRequest(
                            mode = RouteKind.VPN,
                            serverKey = candidate.key,
                            url = "https://connectivitycheck.gstatic.com/generate_204",
                            timeoutMs = 4000
                        )
                    )
                    if (refRes.ok) {
                        failedProbeBackoffUntilMs[pkg] = System.currentTimeMillis() + 15 * 60_000L
                        log("INFO", "$label: сервер ${candidate.label} исправен, но домен пробы не отвечает — пауза 15 мин", pkg)
                        return
                    }
                }
                val errReason = when {
                    vpnRes.regionBlocked -> "region-block"
                    mode == NetworkMode.WHITELIST -> "wl-fail"
                    else -> vpnRes.error.ifBlank { "HTTP ${vpnRes.statusCode}" }
                }
                scoreMatrix.penalize(pkg, candidate.key, errReason, amount = if (vpnRes.regionBlocked) 0.40 else 0.22)
            }
        }
        val pauseMs = if (mode == NetworkMode.WHITELIST) 60_000L else 15 * 60_000L
        failedProbeBackoffUntilMs[pkg] = System.currentTimeMillis() + pauseMs
        val fallback = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rule, srvs)
        updateAppRuntime(pkg, fallback.kind, fallback.serverKey.ifBlank { null }, null, false, "Рабочий маршрут не найден")
        log("WARN", "$label: ни один маршрут не прошёл проверку (пауза ${pauseMs / 60_000} мин)", pkg)
    }

    /** Manual "Проверить все приложения" action requested by the user. */
    fun scanAllApps() {
        if (!_scanning.compareAndSet(false, true)) return
        scope.launch {
            opMutex.withLock {
                _scanning.value = true
                try {
                    _scanProgress.value = "Определяю режим сети..."
                    detectWhitelistMode(immediate = true)
                    val targets = appStates.value.values
                        .filter {
                            val isSys = appIsSystem[it.packageName] ?: it.isSystem
                            val pkg = it.packageName
                            !isSys || pkg == "com.google.android.apps.bard" || pkg == "com.google.android.youtube"
                        }
                        .filterNot { it.packageName == "com.google.android.gsf" }
                        .sortedByDescending { it.lastActiveMs }
                    targets.forEachIndexed { idx, app ->
                        _scanProgress.value = "${idx + 1}/${targets.size}: ${app.appLabel.ifBlank { app.packageName }}"
                        probeAndOptimizeApp(app.packageName, force = true)
                    }
                    persist()
                    log("INFO", "Полная проверка завершена (${targets.size} приложений)")
                } finally {
                    _scanProgress.value = ""
                    _scanning.value = false
                }
            }
        }
    }

    @Synchronized
    fun updateAppRule(rule: AppRule) {
        _rules.value = _rules.value + (rule.packageName to rule)
        if (rule.mode == AppRuleMode.PIN_SERVER && !rule.pinnedServerKey.isNullOrBlank()) {
            ensureServerLoaded(rule.pinnedServerKey)
        }
        val dec = routePlanner.decide(
            rule.packageName, "", "", 443, "tcp",
            _networkMode.value, _networkId.value, rule, _servers.value
        )
        updateAppRuntime(rule.packageName, dec.kind, dec.serverKey.ifBlank { null }, dec.dpiStrategy.ifBlank { null }, true, "правило: ${rule.mode}")
        log("INFO", "Правило для ${appLabels[rule.packageName] ?: rule.packageName}: ${rule.mode}", rule.packageName)
        persist()
    }

    fun resetAppScores(pkg: String) {
        scoreMatrix.resetApp(pkg)
        log("INFO", "Сброшены оценки для ${appLabels[pkg] ?: pkg}", pkg)
        persist()
    }

    @Synchronized
    fun setModeOverride(override: ModeOverride) {
        _settings.value = _settings.value.copy(modeOverride = override)
        val newMode = whitelistDetector.currentMode(override)
        applyNetworkMode(newMode, "ручное переключение: $override")
        persist()
    }

    @Synchronized
    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val requested = transform(_settings.value)
        if ((requested.rootNfqwsEnabled || requested.transparentMode) && !_rootAvailable.value) {
            _rootAvailable.value = rootNfqws.isRootAvailable()
            if (!_rootAvailable.value) log("WARN", "Root недоступен")
        }
        _settings.value = requested.copy(
            rootNfqwsEnabled = requested.rootNfqwsEnabled && _rootAvailable.value,
            transparentMode = requested.transparentMode && _rootAvailable.value
        )
        syncRootNfqwsForMode(_networkMode.value)
        syncTunConfig()
        persist()
    }

    @Synchronized
    fun addSubscription(name: String, url: String, sendHwid: Boolean): Boolean {
        val cleanUrl = url.trim()
        if (!isSubscriptionUrl(cleanUrl) || _subscriptions.value.any { it.url == cleanUrl }) return false
        // The provider counts devices by an ID made of this one: the same link added again must stay the same device.
        val id = SubscriptionFetcher.subscriptionId(cleanUrl)
        val sub = SubscriptionConfig(id = id, name = name.ifBlank { "Подписка" }, url = cleanUrl, sendHwid = sendHwid)
        _subscriptions.value = _subscriptions.value + sub
        persist()
        scope.launch { refreshSubscription(id) }
        return true
    }

    @Synchronized
    fun importRawContent(name: String, content: String): Boolean {
        val id = "import-${UUID.randomUUID().toString().take(6)}"
        val parsed = SubscriptionParser.parse(content, id)
        if (parsed.servers.isEmpty()) {
            log("ERROR", "Импорт не удался: проверьте формат списка")
            return false
        }
        val sub = SubscriptionConfig(
            id = id,
            name = name.ifBlank { "Импорт" },
            url = "",
            lastUpdatedMs = System.currentTimeMillis(),
            serverCount = parsed.servers.size
        )
        _subscriptions.value = _subscriptions.value + sub
        mergeServersForSub(id, parsed.servers)
        log("INFO", "Импортировано ${parsed.servers.size} серверов")
        persist()
        return true
    }

    @Synchronized
    fun removeSubscription(id: String) {
        _subscriptions.value = _subscriptions.value.filterNot { it.id == id }
        mergeServersForSub(id, emptyList())
        persist()
    }

    @Synchronized
    fun toggleSubscriptionHwid(id: String, enabled: Boolean) {
        _subscriptions.value = _subscriptions.value.map { if (it.id == id) it.copy(sendHwid = enabled) else it }
        persist()
    }

    suspend fun refreshSubscription(id: String): Boolean {
        val sub = synchronized(this) {
            val current = _subscriptions.value.firstOrNull { it.id == id } ?: return false
            if (current.url.isBlank() || id in _refreshing.value) return false
            _refreshing.value += id
            current
        }
        try {
            val result = updater.fetch(sub, defaultVpnKey, vpnFirst = _networkMode.value == NetworkMode.WHITELIST)
            return applyRefresh(sub, result)
        } finally {
            synchronized(this) { _refreshing.value -= id }
        }
    }

    @Synchronized
    private fun applyRefresh(sub: SubscriptionConfig, result: SubscriptionFetcher.FetchResult): Boolean {
        // A deletion or settings change while the network request was running wins.
        if (sub !in _subscriptions.value) return false
        val id = sub.id
        val now = System.currentTimeMillis()
        val servers = result.servers.filterNot { isNotice(it) }
        if (result.ok && servers.isEmpty()) {
            // Only a notice instead of servers. lastUpdatedMs stays, so renewal is looked for every half an hour.
            val notice = result.servers.firstOrNull()?.label.orEmpty().take(120).ifBlank { "Провайдер не прислал серверов" }
            _subscriptions.value = _subscriptions.value.map {
                if (it.id == id) it.copy(
                    lastError = notice,
                    expireEpochSec = if (result.expireEpochSec > 0) result.expireEpochSec else it.expireEpochSec
                ) else it
            }
            refreshExpired()
            log("WARN", "Подписка не действует: $notice")
            persist()
            return false
        }
        if (result.ok) {
            mergeServersForSub(id, servers)
            _subscriptions.value = _subscriptions.value.map {
                if (it.id == id) it.copy(
                    lastUpdatedMs = now,
                    lastError = "",
                    serverCount = servers.size,
                    uploadBytes = result.uploadBytes,
                    downloadBytes = result.downloadBytes,
                    totalBytes = result.totalBytes,
                    expireEpochSec = result.expireEpochSec
                ) else it
            }
            log("INFO", "Подписка обновлена: ${servers.size} серверов")
            val wasEnded = sub.ended(); refreshExpired()
            if (wasEnded || health.standby(_servers.value, defaultVpnKey).isEmpty()) {
                nextHuntMs = 0L
                scope.launch { huntServers("обновилась подписка") }
            }
            persist()
            return true
        } else {
            _subscriptions.value = _subscriptions.value.map {
                if (it.id == id) it.copy(lastError = result.error) else it
            }
            log("ERROR", "Ошибка обновления подписки")
            persist()
            return false
        }
    }

    private var emptyRetryAt = 0L

    /** A subscription added where the provider's site did not open gets its servers as soon as it does. */
    fun retryEmptySubscriptions() {
        val now = System.currentTimeMillis()
        val empty = _subscriptions.value.filter { it.enabled && it.url.isNotBlank() && it.serverCount == 0 && it.lastError.isNotBlank() }
        if (empty.isEmpty() || now < emptyRetryAt) return
        emptyRetryAt = now + 30_000L
        scope.launch { empty.forEach { refreshSubscription(it.id) } }
    }

    fun refreshAllSubscriptions() {
        scope.launch {
            _subscriptions.value.filter { it.enabled && it.url.isNotBlank() }.forEach { refreshSubscription(it.id) }
        }
    }

    private fun mergeServersForSub(subId: String, newList: List<ServerEntry>) {
        val previous = _servers.value
        val moved = successors(catalog.entries.filter { it.subscriptionId == subId }, newList)
        catalog.replace(subId, newList)
        val merged = catalog.routes
        _servers.value = merged
        val keys = merged.mapTo(mutableSetOf()) { it.key }
        val gone = previous.filter { it.key !in keys }.map { it.key }
        // The server the user pinned an application to has got new settings: follow it.
        if (moved.isNotEmpty()) {
            _rules.value = _rules.value.mapValues { (_, rule) ->
                val next = moved[rule.pinnedServerKey]
                if (next != null && rule.pinnedServerKey !in keys) rule.copy(pinnedServerKey = next) else rule
            }
            moved[scoreMatrix.chosen]?.takeIf { scoreMatrix.chosen !in keys }?.let { next ->
                scoreMatrix.chosen = next
                _settings.value = _settings.value.copy(chosenServer = next)
            }
            for ((id, good) in lastGood) lastGood[id] = good.map { if (it in keys) it else moved[it] ?: it }
        }
        scoreMatrix.pruneRemovedServers(keys)
        refreshDefaultVpnKey()
        syncTunConfig()
        recomputeAppStates()
        // Connections opened through the old settings may still be alive: let them finish.
        if (gone.isNotEmpty()) scope.launch {
            delay(60_000)
            val current = _servers.value.mapTo(HashSet()) { it.key }
            for (key in gone) {
                if (key in current) continue
                loadedServerCache.remove(key)
                if (backend.isAvailable) backend.removeServer(key)
            }
        }
    }

    /**
     * A provider that replaces its servers leaves the old ones silent. When nothing of a subscription answers any more,
     * ask for its current list at once instead of waiting for the usual hour; again only after 20 min, 40 min, ... 3 h.
     */
    private fun refreshSilentSubscriptions() {
        val now = System.currentTimeMillis()
        for (sub in _subscriptions.value) {
            if (!sub.enabled || sub.url.isBlank() || sub.ended(now)) continue
            val own = catalog.entries.filter { it.subscriptionId == sub.id && it.supported }
            if (own.isEmpty()) continue
            if (own.any { health.isLive(it.key, now) }) { earlyRefresh.remove(sub.id); continue }
            if (own.count { health.isDead(it.key, now) } < minOf(own.size, 10)) continue
            val (last, times) = earlyRefresh[sub.id] ?: (0L to 0)
            if (now - last < minOf(20L * 60_000 shl minOf(times, 5), 3 * 3600_000L)) continue
            if (now - sub.lastUpdatedMs < 10 * 60_000L) continue
            earlyRefresh[sub.id] = now to times + 1
            log("INFO", "Серверы подписки молчат, проверяю, не заменил ли их провайдер")
            scope.launch { refreshSubscription(sub.id) }
        }
    }

    private fun recomputeAppStates() {
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rls = _rules.value
        val before = appStates.value
        val next = before.toMutableMap()
        for ((pkg, prev) in next) {
            val dec = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rls[pkg], srvs)
            if (prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null }) {
                val rec = scoreMatrix.get(pkg, if (dec.kind == RouteKind.VPN) dec.serverKey else dec.kind.name)
                next[pkg] = prev.copy(
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    score = rec.score
                )
            }
        }
        statistics.reconcile(before, next)
    }

    @Synchronized
    fun ensureServerLoaded(key: String): Boolean = ensureServerLoaded(key, waysTo(key))

    private fun ensureServerLoaded(key: String, via: List<ServerEntry?>): Boolean {
        val ways = via.map { it?.key.orEmpty() }
        if (!backend.isAvailable) return false
        if (key.isBlank()) return false
        val loaded = loadedServerCache[key]
        if (loaded == ways) return true
        val srv = _servers.value.firstOrNull { it.key == key && it.supported } ?: return false
        val outbound = outbound(srv, via)
        if (loaded != null && srv.movable && backend.leadServer(key, outbound)) {
            loadedServerCache[key] = ways
            return true
        }
        val res = backend.upsertServer(key, outbound)
        if (res.isFailure) {
            log("ERROR", "Не удалось загрузить конфигурацию сервера")
            return false
        }
        loadedServerCache[key] = ways
        return true
    }

    private fun refreshDefaultVpnKey() {
        val srvs = _servers.value
        val wl = _networkMode.value == NetworkMode.WHITELIST
        val live = health.live(srvs)
        val current = live.firstOrNull { it.key == preferred }
        val fastest = live.firstOrNull()
        val keep = current != null && fastest != null &&
            (ServerHealth.isDomesticExit(fastest) || !ServerHealth.isDomesticExit(current)) &&
            (health.cost(current.key) ?: 0) < (health.cost(fastest.key) ?: 0) * 5 / 4 + 60
        val chosen = live.firstOrNull { it.key == scoreMatrix.chosen } ?: live.firstOrNull { it.key == scoreMatrix.steady }
            // On a new network nothing is known yet, but its connections go on: it is looked at first.
            ?: srvs.firstOrNull { live.isEmpty() && it.key == scoreMatrix.steady && loadedServerCache.containsKey(it.key) && !health.isDead(it.key) }
        val best = chosen ?: (if (keep) current else fastest) ?: if (wl) {
            scoreMatrix.bestWhitelistVerifiedServer(srvs)
                ?: scoreMatrix.bestServer(
                    pkg = "com.google.android.apps.bard",
                    candidates = srvs,
                    whitelistMode = true
                )
        } else {
            scoreMatrix.bestServer(
                pkg = "com.google.android.apps.bard",
                candidates = srvs,
                whitelistMode = false
            )
        }
        defaultVpnKey = best?.key.orEmpty()
        _activeServer.value = best
        preferred = defaultVpnKey
    }

    private fun syncTunConfig() {
        if (!backend.isAvailable || !vpnRunning.value) return
        val cfg = _settings.value
        if (defaultVpnKey.isNotBlank()) ensureServerLoaded(defaultVpnKey)
        val spare = health.standby(_servers.value, defaultVpnKey).filter { ensureServerLoaded(it.key) }.map { it.key }
        val dropped = generateSequence { droppedKeys.poll() }.toList()
        val quiet = _servers.value.firstOrNull { it.key == defaultVpnKey && it.movable }?.let { entry(it) }?.key?.takeIf { ensureServerLoaded(it) }.orEmpty()
        backend.updateTun(
            standby = spare,
            dropped = dropped,
            mode = _networkMode.value,
            networkId = _networkId.value,
            localDns = networkDns ?: cfg.localDns,
            remoteDns = cfg.remoteDns,
            defaultVpnKey = defaultVpnKey,
            splitDns = cfg.splitDnsEnabled,
            hasIpv6 = hasGlobalIpv6,
            ownHosts = ownHosts(),
            quic = cfg.quicEnabled,
            quiet = quiet,
            awake = awake
        )
    }

    /** Sites of subscriptions: they are looked up directly even when every server is silent. */
    fun ownHosts(): List<String> = _subscriptions.value.mapNotNull { sub ->
        runCatching { java.net.URI(sub.url).host?.lowercase() }.getOrNull()
    }.distinct()

    fun saveDpiStrategy(networkId: String, domain: String, strategy: String, latencyMs: Long) {
        dpiStrategies.save(networkId, domain, strategy, latencyMs, ok = true)
        backend.setDpiStrategy(networkId, domain, strategy)
        scoreMatrix.clearDpiCooldown()
        _dpiList.value = dpiStrategies.allRecords()
        persist()
    }

    private fun updateAppRuntime(
        pkg: String,
        route: RouteKind,
        serverKey: String?,
        dpiStrategy: String?,
        healthOk: Boolean,
        reason: String
    ) {
        val rec = scoreMatrix.get(pkg, if (route == RouteKind.VPN && serverKey != null) serverKey else route.name)
        statistics.modify(pkg) { prev ->
            (prev ?: AppRuntimeState(packageName = pkg, appLabel = appLabels[pkg] ?: pkg,
                isSystem = appIsSystem[pkg] ?: false)).copy(
                currentRoute = route, currentServerKey = serverKey, currentDpiStrategy = dpiStrategy,
                score = rec.score, latencyMs = rec.avgLatencyMs, healthOk = healthOk,
                lastReason = reason, lastActiveMs = System.currentTimeMillis()
            )
        }
    }

    fun prepareDefaultServer(): String {
        refreshDefaultVpnKey()
        return defaultVpnKey.takeIf { ensureServerLoaded(it) }.orEmpty()
    }

    fun getDefaultVpnKey(): String = defaultVpnKey

    /** The state at the moment of a problem, without names. */
    fun stateWords(): String {
        val all = _servers.value
        val now = all.find { it.key == defaultVpnKey }
        return listOf(
            "сеть ${_networkLabel.value}" + operatorName.let { if (it.isBlank()) "" else " $it" },
            "режим ${_networkMode.value}", "VPN ${connection.state.value}",
            "серверов работает ${health.live(all).size} из ${all.size}",
            if (now == null) "сервер не выбран" else "сервер ${SubscriptionParser.kindName(now)}" +
                (if (health.isThrough(now.key)) " через мост" else "") + (health.latency(now.key)?.let { ", сайт за $it мс" } ?: ", не отвечает")
        ).joinToString(", ")
    }

    fun clearLogs() = diagnostics.clear()

    @Suppress("UNUSED_PARAMETER")
    fun log(level: String, message: String, pkg: String = "") {
        diagnostics.record(level, message)
        // Off unless asked for: adb shell setprop log.tag.ShieldAI DEBUG
        if (android.util.Log.isLoggable("ShieldAI", android.util.Log.DEBUG)) android.util.Log.d("ShieldAI", "[$level] $message")
    }

    @Synchronized
    fun persist() {
        try {
            store.save(
                PersistedState(
                subscriptions = _subscriptions.value,
                servers = catalog.entries,
                rules = _rules.value,
                scores = scoreMatrix.snapshot(),
                dpiStrategies = dpiStrategies.snapshot(),
                settings = _settings.value,
                lastGood = lastGood.toMap(),
                checkedAt = checkedAt.toMap()
            )
            )
        } catch (_: java.io.IOException) {
            storageIssue.value = "Не удалось сохранить данные. Проверьте свободное место."
            log("ERROR", storageIssue.value)
        }
    }

    private companion object {
        /** The words of the core, see stack.rs. */
        const val OPENED_THROUGH = "opened through a server"
        /** With traffic flowing or a recent check there is nothing to verify. */
        const val IDLE_CHECK_MS = 60_000L
        const val STANDBY_CHECK_MS = 8 * 60_000L
        /** Entries kept for a server that can change them. */
        private const val WAYS = 3
        private const val STEADY = "steady"
        private const val PROVEN = "all:"
        private const val PROVEN_KEPT = 300
        private const val CHECK_EVERY_MS = 12 * 3600_000L
        private const val QUIET_AT_ONCE = 12
        /** A server that one entry does not lead to may open through another. */
        private const val ENTRIES = 3
        /** How much slower a server may be for the sake of QUIC. */
        private const val QUIC_WORTH_MS = 200L
        private val REVIVE_AFTER_MS = longArrayOf(3_000L, 6_000L, 15_000L)
        private const val STEADY_LOOK = 24
        private const val STEADY_EVERY_MS = 5 * 60_000L
        private const val FASTEST_EVERY_MS = 6 * 3600_000L
        const val HEALTH_URL = "https://connectivitycheck.gstatic.com/generate_204"
    }

    private fun extractHost(url: String): String {
        return try {
            java.net.URI(url).host.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}
