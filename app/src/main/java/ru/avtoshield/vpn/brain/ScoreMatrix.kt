package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.ScoreRecord
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag
import kotlin.math.max
import kotlin.math.min

/**
 * Two-dimensional self-learning matrix: (packageName, routeId) -> ScoreRecord.
 * routeId is "DIRECT", "DPI_BYPASS", or server.key.
 */
class ScoreMatrix(
    initial: Map<String, Map<String, ScoreRecord>> = emptyMap(),
    val health: ServerHealth = ServerHealth()
) {
    /** The server chosen by the user for everything, used while it works. */
    @Volatile var chosen = ""

    /** A server whose connections outlive a change of the way to it, see BrainController.findSteady. */
    @Volatile var steady = ""


    companion object {
        const val ROUTE_DIRECT = "DIRECT"
        const val ROUTE_DPI = "DPI_BYPASS"
    }

    private val matrix: MutableMap<String, MutableMap<String, ScoreRecord>> =
        initial.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()

    @Synchronized
    fun get(pkg: String, routeId: String): ScoreRecord {
        return matrix[pkg]?.get(routeId) ?: ScoreRecord()
    }

    @Synchronized
    fun reward(
        pkg: String,
        routeId: String,
        amount: Double = 0.14,
        latencyMs: Long = 0L,
        whitelistVerified: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ScoreRecord {
        val row = matrix.getOrPut(pkg) { mutableMapOf() }
        val prev = row[routeId] ?: ScoreRecord()
        val nextLat = when {
            latencyMs <= 0L -> prev.avgLatencyMs
            prev.avgLatencyMs <= 0L -> latencyMs
            else -> ((prev.avgLatencyMs * 0.7) + (latencyMs * 0.3)).toLong()
        }
        val next = prev.copy(
            score = min(1.0, prev.score + amount),
            success = prev.success + 1,
            avgLatencyMs = nextLat,
            lastOkMs = nowMs,
            lastErr = "",
            badUntilMs = 0L,
            uses = prev.uses + 1,
            whitelistVerified = prev.whitelistVerified || whitelistVerified
        )
        row[routeId] = next
        return next
    }

    @Synchronized
    fun penalize(
        pkg: String,
        routeId: String,
        reason: String,
        amount: Double = 0.25,
        cooldownMs: Long = 10 * 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ): ScoreRecord {
        changes.incrementAndGet()
        val row = matrix.getOrPut(pkg) { mutableMapOf() }
        val prev = row[routeId] ?: ScoreRecord()
        val next = prev.copy(
            score = max(0.0, prev.score - amount),
            fail = prev.fail + 1,
            lastErr = reason,
            badUntilMs = max(prev.badUntilMs, nowMs + cooldownMs),
            uses = prev.uses + 1,
            whitelistVerified = if (reason.startsWith("wl-fail")) false else prev.whitelistVerified
        )
        row[routeId] = next
        return next
    }

    /** Subscriptions that have ended: their servers are the last resort. */
    @Volatile var expired: Set<String> = emptySet()

    private val changes = java.util.concurrent.atomic.AtomicLong()

    /** Grows whenever a server may have become better or worse, so that cached choices are dropped. */
    val version: Long get() = changes.get() + health.version

    @Synchronized
    fun isBenched(pkg: String, routeId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val rec = matrix[pkg]?.get(routeId) ?: return false
        return rec.badUntilMs > nowMs
    }

    @Synchronized
    fun bestServer(
        pkg: String,
        candidates: List<ServerEntry>,
        whitelistMode: Boolean,
        excludeKeys: Set<String> = emptySet(),
        ignoreCooldown: Boolean = false,
        preferGeminiTag: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ServerEntry? {
        val usable = candidates.filter { it.supported && it.key !in excludeKeys }
        if (usable.isEmpty()) return null
        // Among hundreds of servers most may be unreachable: stay within those known to work right now.
        val live = usable.filter { health.isLive(it.key, nowMs) }
        live.firstOrNull { it.key == chosen }?.let { return it }
        val isGemini = preferGeminiTag || pkg.lowercase().contains("bard") || pkg.lowercase().contains("gemini")
        if (!isGemini) live.firstOrNull { it.key == steady }?.let { return it }
        // A way through another server is longer: it is for what the servers that open directly cannot do.
        val direct = live.filter { !health.isThrough(it.key) || (isGemini && ServerTag.GEMINI in it.tags) }
        val supported = (if (direct.any { !ServerHealth.isDomesticExit(it) }) direct else live).ifEmpty { usable }
        val isYoutube = pkg.lowercase().contains("youtube")

        fun rank(s: ServerEntry): Double {
            val rec = matrix[pkg]?.get(s.key) ?: ScoreRecord()
            var r = rec.score
            // Bonus for matching server tags when no strong history exists yet.
            if (rec.uses == 0) {
                if (whitelistMode && ServerTag.WHITELIST in s.tags) r += 0.45
                if (isGemini && ServerTag.GEMINI in s.tags) r += 0.30
                if (isYoutube && ServerTag.YOUTUBE in s.tags) r += 0.25
                if (ServerTag.AUTO in s.tags) r += 0.05
            } else if (whitelistMode && rec.whitelistVerified) {
                r += 0.30
            } else if (whitelistMode && ServerTag.WHITELIST in s.tags) {
                r += 0.15
            }
            if (!whitelistMode) {
                if (isGemini && ServerTag.GEMINI in s.tags && rec.uses > 0) r += 0.30
                if (isYoutube && ServerTag.YOUTUBE in s.tags && rec.uses > 0) r += 0.25
                // Prefer ordinary/tagged servers over WL relays in normal mode (even if WL scored 1.00 on LTE).
                if (ServerTag.WHITELIST in s.tags && ServerTag.YOUTUBE !in s.tags && ServerTag.GEMINI !in s.tags) {
                    r -= 0.60
                }
            }
            // Mild latency preference (lower latency -> higher rank, max +0.10 bonus).
            val lat = if (rec.avgLatencyMs > 0) rec.avgLatencyMs else s.globalLatencyMs
            if (lat > 0) {
                r += max(0.0, (1500.0 - min(1500.0, lat.toDouble())) / 15000.0)
            }
            // The user's main wish is a fast server: among live ones speed decides.
            health.latency(s.key, nowMs)?.let { r += 0.40 + max(0.0, 0.60 - it / 2500.0) }
            // And who answers first is not always who downloads fastest.
            r += 0.30 * health.quickness(s.key, nowMs)
            if (health.isDead(s.key, nowMs)) r -= 0.80
            if (s.subscriptionId in expired) r -= 1.0
            // Opens nothing that is blocked in Russia: only for want of anything else.
            if (ServerHealth.isDomesticExit(s)) r -= 1.5
            // Slight penalty for benched servers when ignoreCooldown is used as fallback.
            if (rec.badUntilMs > nowMs) {
                r -= 0.40
            }
            return r
        }

        val activePool = if (ignoreCooldown) {
            supported
        } else {
            supported.filter { (matrix[pkg]?.get(it.key)?.badUntilMs ?: 0L) <= nowMs }
        }
        val pool = activePool.ifEmpty { if (ignoreCooldown) supported else return null }
        return pool.maxByOrNull(::rank)
    }

    @Synchronized
    fun bestWhitelistVerifiedServer(
        candidates: List<ServerEntry>,
        nowMs: Long = System.currentTimeMillis()
    ): ServerEntry? {
        val supported = candidates.filter { it.supported }.associateBy { it.key }
        if (supported.isEmpty()) return null
        val stats = mutableMapOf<String, Pair<Double, Long>>()
        for ((_, row) in matrix) {
            for ((routeId, rec) in row) {
                if (routeId !in supported || !rec.whitelistVerified || rec.badUntilMs > nowMs) continue
                val prev = stats[routeId]
                val lat = if (rec.avgLatencyMs > 0) rec.avgLatencyMs else Long.MAX_VALUE
                if (prev == null || rec.score > prev.first || (rec.score == prev.first && lat < prev.second)) {
                    stats[routeId] = rec.score to lat
                }
            }
        }
        val bestKey = stats.entries.maxWithOrNull(
            compareBy<Map.Entry<String, Pair<Double, Long>>> { it.value.first }
                .thenByDescending { it.value.second }
        )?.key ?: return null
        return supported[bestKey]
    }

    @Synchronized
    fun resetApp(pkg: String) {
        changes.incrementAndGet()
        matrix.remove(pkg)
    }

    @Synchronized
    fun clearDpiCooldown() {
        for ((pkg, row) in matrix) {
            val rec = row[ROUTE_DPI] ?: continue
            if (rec.badUntilMs > 0L) {
                row[ROUTE_DPI] = rec.copy(badUntilMs = 0L, lastErr = "")
                matrix[pkg] = row
            }
        }
    }

    @Synchronized
    fun pruneRemovedServers(validServerKeys: Set<String>) {
        // Keep DIRECT and DPI_BYPASS plus any server still present in subscriptions.
        for ((_, row) in matrix) {
            row.keys.removeAll { it != ROUTE_DIRECT && it != ROUTE_DPI && it !in validServerKeys }
        }
    }

    @Synchronized
    fun snapshot(): Map<String, Map<String, ScoreRecord>> {
        return matrix.mapValues { (_, v) -> v.toMap() }
    }
}
