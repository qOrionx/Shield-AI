package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure decision engine determining the exact route for every (package, domain, dstIp) flow.
 *
 * Decision ladder:
 * 1. Automatic LAN / Tailscale -> DIRECT
 * 2. Manual user rule (FORCE_DIRECT / FORCE_DPI / FORCE_VPN_AUTO / PIN_SERVER / BLOCK)
 * 3. WHITELIST mode -> NEVER uses DPI_BYPASS; RU-white stays DIRECT; everything else uses best WL/verified VPN
 * 4. NORMAL mode:
 *    - RU_DIRECT profile / Russian domain (when not blocked) -> DIRECT (falls back to VPN if benched)
 *    - DPI_PREFERRED profile / DPI domain -> DPI_BYPASS (falls back to VPN if benched)
 *    - GEO_SENSITIVE profile / Gemini / AI / blocked / learned auto-VPN domain -> best VPN server
 *    - GENERAL -> DIRECT (if healthy) -> DPI_BYPASS (if tried & ok) -> best VPN server for this app
 */
class RoutePlanner(
    private val scoreMatrix: ScoreMatrix,
    private val dpiStrategies: DpiStrategyManager
) {
    private val autoVpnDomains = ConcurrentHashMap<String, Long>()
    private val sharedApexDomains = setOf(
        "google.com", "googleapis.com", "gstatic.com", "googleusercontent.com",
        "cloudflare.com", "amazonaws.com", "akamai.net", "azure.com", "apple.com"
    )

    val sites = SiteServers()

    fun markAutoVpnDomain(domain: String, ttlMs: Long = 6 * 3600_000L, nowMs: Long = System.currentTimeMillis()) {
        val raw = domain.lowercase().trimEnd('.').removePrefix("www.")
        if (raw.isBlank() || raw.startsWith("stun.") || raw.startsWith("turn.")) return
        val base = SeedRules.extractBaseDomain(raw)
        if (base.isBlank() || SeedRules.isRussianDomain(base)) return
        // Never promote shared multi-tenant apex domains (e.g. google.com from stun.l.google.com).
        val key = if (base in sharedApexDomains) raw else base
        if (key in sharedApexDomains) return
        autoVpnDomains[key] = nowMs + ttlMs
    }

    fun isAutoVpnDomain(domain: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val raw = domain.lowercase().trimEnd('.').removePrefix("www.")
        if (raw.isBlank()) return false
        val base = SeedRules.extractBaseDomain(raw)
        val candidates = if (base.isNotBlank() && base != raw) listOf(raw, base) else listOf(raw)
        for (key in candidates) {
            val exp = autoVpnDomains[key] ?: continue
            if (exp <= nowMs) {
                autoVpnDomains.remove(key)
                continue
            }
            return true
        }
        return false
    }

    fun decide(
        pkg: String,
        domain: String,
        dstIp: String,
        dstPort: Int,
        proto: String,
        networkMode: NetworkMode,
        networkId: String,
        rule: AppRule?,
        servers: List<ServerEntry>,
        nowMs: Long = System.currentTimeMillis()
    ): RouteDecision {
        // 1. Automatic routes bypass LAN & Tailscale.
        if ((rule == null || rule.mode == AppRuleMode.AUTO) && SeedRules.isLanOrTailscaleIp(dstIp)) {
            return RouteDecision(RouteKind.DIRECT, pinned = true)
        }

        if (rule == null || rule.mode == AppRuleMode.AUTO || rule.mode == AppRuleMode.FORCE_VPN_AUTO) sites.serverFor(domain, nowMs)?.let { own ->
            if (!scoreMatrix.health.isDead(own, nowMs) && servers.any { it.key == own && it.supported })
                return RouteDecision(RouteKind.VPN, serverKey = own)
        }

        val whitelist = networkMode == NetworkMode.WHITELIST
        val bestDpi = if (!whitelist && domain.isNotBlank()) {
            dpiStrategies.getStrategy(networkId, domain)?.strategy ?: "oob-midsld"
        } else {
            "oob-midsld"
        }

        // 2. Manual user overrides (safety: DPI_BYPASS automatically pauses during WHITELIST).
        if (rule != null) {
            when (rule.mode) {
                AppRuleMode.BLOCK -> return RouteDecision(RouteKind.BLOCK)
                AppRuleMode.FORCE_DIRECT -> return RouteDecision(RouteKind.DIRECT, pinned = true)
                AppRuleMode.FORCE_DPI -> {
                    return if (!whitelist) {
                        RouteDecision(RouteKind.DPI_BYPASS, dpiStrategy = bestDpi, dropQuic = proto == "udp" && dstPort == 443)
                    } else {
                        pickVpnOrDirect(pkg, servers, whitelist = true, nowMs = nowMs)
                    }
                }
                AppRuleMode.PIN_SERVER -> {
                    val pinned = rule.pinnedServerKey?.let { key -> servers.firstOrNull { it.key == key && it.supported } }
                    val isDpiApp = SeedRules.classifyPackage(pkg) == SeedRules.AppProfile.DPI_PREFERRED || SeedRules.isDpiDomain(domain)
                    if (pinned != null) {
                        return RouteDecision(RouteKind.VPN, serverKey = pinned.key, dropQuic = isDpiApp, pinned = true)
                    }
                    return RouteDecision(RouteKind.BLOCK)
                }
                AppRuleMode.FORCE_VPN_AUTO -> {
                    val isDpiApp = SeedRules.classifyPackage(pkg) == SeedRules.AppProfile.DPI_PREFERRED || SeedRules.isDpiDomain(domain)
                    return pickVpnOrDirect(pkg, servers, whitelist, dropQuic = isDpiApp, nowMs = nowMs)
                        .let { if (it.kind == RouteKind.VPN) it else RouteDecision(RouteKind.BLOCK) }
                }
                AppRuleMode.AUTO -> Unit
            }
        }

        val profile = SeedRules.classifyPackage(pkg)
        val isRuDomain = SeedRules.isRussianDomain(domain)
        val isGeminiDomain = SeedRules.isGeminiDomain(domain)
        val isGeoSensitiveDomain = SeedRules.isGeoSensitiveDomain(domain)
        val isBlockedDomain = SeedRules.isBlockedDomain(domain) || isAutoVpnDomain(domain, nowMs)
        val isDpiDomain = SeedRules.isDpiDomain(domain)
        val isVideoOrDpi = profile == SeedRules.AppProfile.DPI_PREFERRED || isDpiDomain

        // 3. WHITELIST mode: DPI-bypass is OFF; RU stays DIRECT; everything else -> WL VPN server.
        if (whitelist) {
            if ((profile == SeedRules.AppProfile.RU_DIRECT || isRuDomain) && !isGeminiDomain && !isGeoSensitiveDomain &&
                !scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)
            ) {
                return RouteDecision(RouteKind.DIRECT)
            }
            return pickVpnOrDirect(
                pkg, servers, whitelist = true,
                preferGeminiTag = isGeminiDomain,
                dropQuic = isVideoOrDpi,
                nowMs = nowMs
            )
        }

        // 4. NORMAL mode autonomous ladder.
        if (isGeminiDomain || isGeoSensitiveDomain || isBlockedDomain || profile == SeedRules.AppProfile.GEO_SENSITIVE) {
            return pickVpnOrDirect(
                pkg, servers, whitelist = false,
                preferGeminiTag = isGeminiDomain || pkg.lowercase().contains("bard") || pkg.lowercase().contains("gemini"),
                nowMs = nowMs
            )
        }

        if ((profile == SeedRules.AppProfile.RU_DIRECT || isRuDomain) &&
            !scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)
        ) {
            return RouteDecision(RouteKind.DIRECT)
        }

        if (isVideoOrDpi) {
            if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, nowMs)) {
                return RouteDecision(
                    kind = RouteKind.DPI_BYPASS,
                    dpiStrategy = bestDpi,
                    dropQuic = true
                )
            }
            return pickVpnOrDirect(pkg, servers, whitelist = false, dropQuic = true, nowMs = nowMs)
        }

        // GENERAL apps: try DIRECT -> DPI_BYPASS -> best per-app VPN server.
        if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)) {
            return RouteDecision(RouteKind.DIRECT)
        }
        if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, nowMs)) {
            return RouteDecision(
                kind = RouteKind.DPI_BYPASS,
                dpiStrategy = bestDpi,
                dropQuic = true
            )
        }
        // Nothing here is hidden from the site: these applications start directly. But a server picked by the user is
        // picked for everything.
        return pickVpnOrDirect(pkg, servers, whitelist = false, nowMs = nowMs)
            .copy(mayGoDirect = scoreMatrix.chosen.isBlank())
    }

    private data class Pick(val servers: List<ServerEntry>, val version: Long, val atMs: Long, val key: String?)
    private val picks = java.util.concurrent.ConcurrentHashMap<String, Pick>()

    /** Ranking goes through hundreds of servers, while applications open connections in bursts. */
    private fun pickVpnOrDirect(
        pkg: String, servers: List<ServerEntry>, whitelist: Boolean,
        preferGeminiTag: Boolean = false, dropQuic: Boolean = false, nowMs: Long
    ): RouteDecision {
        val id = "$pkg|$whitelist|$preferGeminiTag|${scoreMatrix.chosen}|${scoreMatrix.steady}"
        val version = scoreMatrix.version
        val known = picks[id]?.takeIf { it.servers === servers && it.version == version && nowMs - it.atMs in 0..5_000L }
        val key = if (known != null) known.key else {
            rankServers(pkg, servers, whitelist, preferGeminiTag, dropQuic, nowMs).serverKey.ifBlank { null }
                .also { picks[id] = Pick(servers, version, nowMs, it) }
        }
        return if (key != null) RouteDecision(RouteKind.VPN, serverKey = key, dropQuic = dropQuic)
        else RouteDecision(RouteKind.DIRECT)
    }

    private fun rankServers(
        pkg: String,
        servers: List<ServerEntry>,
        whitelist: Boolean,
        preferGeminiTag: Boolean = false,
        dropQuic: Boolean = false,
        nowMs: Long
    ): RouteDecision {
        val chosen = scoreMatrix.bestServer(
            pkg, servers,
            whitelistMode = whitelist,
            preferGeminiTag = preferGeminiTag,
            nowMs = nowMs
        ) ?: scoreMatrix.bestServer(
            pkg, servers,
            whitelistMode = whitelist,
            ignoreCooldown = true,
            preferGeminiTag = preferGeminiTag,
            nowMs = nowMs
        )
        return if (chosen != null) {
            RouteDecision(RouteKind.VPN, serverKey = chosen.key, dropQuic = dropQuic)
        } else {
            RouteDecision(RouteKind.DIRECT)
        }
    }
}
