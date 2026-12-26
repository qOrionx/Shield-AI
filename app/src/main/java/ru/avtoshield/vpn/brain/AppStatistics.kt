package ru.avtoshield.vpn.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.TelemetryEvent

/** Publish once per JNI batch. A stale flow can contribute bytes, never route health. */
internal class AppStatistics {
    private val entries = MutableStateFlow<Map<String, AppRuntimeState>>(emptyMap())
    val states = entries.asStateFlow()

    fun modify(pkg: String, action: (AppRuntimeState?) -> AppRuntimeState) {
        entries.update { it + (pkg to action(it[pkg])) }
    }

    fun mergeNew(apps: Map<String, AppRuntimeState>) {
        entries.update { apps + it }
    }

    fun reconcile(before: Map<String, AppRuntimeState>, after: Map<String, AppRuntimeState>) {
        entries.update { current ->
            val next = current.toMutableMap()
            for ((pkg, app) in after) {
                val live = current[pkg] ?: continue
                val old = before[pkg] ?: continue
                if (old !== app && old.currentRoute == live.currentRoute && old.currentServerKey == live.currentServerKey) {
                    next[pkg] = live.copy(currentRoute = app.currentRoute, currentServerKey = app.currentServerKey,
                        currentDpiStrategy = app.currentDpiStrategy, score = app.score,
                        latencyMs = 0, lastReason = "", healthOk = true)
                }
            }
            next
        }
    }

    private val failures = HashMap<String, java.util.ArrayDeque<Long>>()

    /**
     * True - the application gets answers, false - it has failed several times and nothing has opened since, null - the
     * event proves nothing. QUIC that does not pass is not a failure: applications repeat over TCP.
     */
    private fun verdict(ev: TelemetryEvent, now: Long): Boolean? = when {
        ev.outcome == "open" || ev.outcome == "tls_ok" || ev.outcome == "ok" && ev.rxBytes > 0 -> { failures.remove(ev.pkg); true }
        ev.outcome == "ok" || ev.proto == "udp" -> null
        else -> {
            val times = failures.getOrPut(ev.pkg) { java.util.ArrayDeque() }
            times.addLast(now)
            while (now - times.first() > FAILURE_WINDOW_MS) times.removeFirst()
            if (times.size >= FAILURES) false else null
        }
    }

    @Synchronized
    fun applyBatch(events: List<TelemetryEvent>, stale: Set<Int>, now: Long) {
        if (events.isEmpty()) return
        val routes = entries.value
        val verdicts = events.mapIndexed { index, ev ->
            val app = routes[ev.pkg]
            val active = if (app?.currentRoute == RouteKind.VPN) "VPN:${app.currentServerKey}" else app?.currentRoute?.name
            if (app == null || index in stale) null
            // A failure on a way the application has already left says nothing; an answer is an answer by any way.
            else if (ev.route != active && ev.outcome !in ANSWERS) null
            else verdict(ev, now)
        }
        entries.update { current ->
            val next = current.toMutableMap()
            for ((index, ev) in events.withIndex()) {
                val app = next[ev.pkg] ?: continue
                val active = if (app.currentRoute == RouteKind.VPN) "VPN:${app.currentServerKey}" else app.currentRoute.name
                val valid = index !in stale && ev.route == active
                next[ev.pkg] = app.copy(
                    txBytes = app.txBytes + ev.txBytes, rxBytes = app.rxBytes + ev.rxBytes,
                    latencyMs = ev.latencyMs.takeIf { valid && it > 0 } ?: app.latencyMs,
                    lastActiveMs = now,
                    healthOk = verdicts[index] ?: app.healthOk
                )
            }
            next
        }
    }

    private companion object {
        const val FAILURES = 3
        const val FAILURE_WINDOW_MS = 60_000L
        val ANSWERS = setOf("open", "ok", "tls_ok")
    }
}
