package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.DpiStrategyManager
import ru.avtoshield.vpn.brain.RoutePlanner
import ru.avtoshield.vpn.brain.ScoreMatrix
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag

class RoutePlannerTest {

    private val srvNormal = ServerEntry("s1", "🇫🇮 Finland", "vless", outboundJson = "{}", subscriptionId = "sub")
    private val srvGemini = ServerEntry("s2", "🇺🇸 Gemini", "vless", outboundJson = "{}", subscriptionId = "sub", tags = setOf(ServerTag.GEMINI))
    private val srvWl = ServerEntry("s3", "📱 Белые списки 1", "vless", outboundJson = "{}", subscriptionId = "sub", tags = setOf(ServerTag.WHITELIST))
    private val allServers = listOf(srvNormal, srvGemini, srvWl)

    @Test
    fun `always bypasses LAN and Tailscale`() {
        val planner = RoutePlanner(ScoreMatrix(), DpiStrategyManager())
        assertEquals(
            RouteKind.DIRECT,
            planner.decide("com.google.android.apps.bard", "", "192.168.1.1", 443, "tcp", NetworkMode.WHITELIST, "cell", null, allServers).kind
        )
        assertEquals(
            RouteKind.DIRECT,
            planner.decide("com.google.android.apps.bard", "", "100.64.0.1", 443, "tcp", NetworkMode.WHITELIST, "cell", null, allServers).kind
        )
        assertEquals(
            RouteKind.DIRECT,
            planner.decide("com.google.android.apps.bard", "", "fd7a:115c:a1e0:ab12::1", 443, "tcp", NetworkMode.WHITELIST, "cell", null, allServers).kind
        )
    }

    @Test
    fun `routes VK and MAX direct, YouTube DPI in normal and WL-VPN in whitelist, Gemini to Gemini server`() {
        val dpi = DpiStrategyManager()
        dpi.save("wifi:home", "googlevideo.com", "split-midsld", 120, ok = true)
        val planner = RoutePlanner(ScoreMatrix(), dpi)

        // VK & MAX -> DIRECT in both NORMAL and WHITELIST
        assertEquals(RouteKind.DIRECT, planner.decide("com.vkontakte.android", "vk.com", "87.240.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi:home", null, allServers).kind)
        assertEquals(RouteKind.DIRECT, planner.decide("ru.oneme.app", "max.ru", "95.163.1.1", 443, "tcp", NetworkMode.WHITELIST, "cell", null, allServers).kind)

        // YouTube -> DPI_BYPASS with learned strategy in NORMAL mode
        val ytNorm = planner.decide("com.google.android.youtube", "rr1---sn-x.googlevideo.com", "142.250.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi:home", null, allServers)
        assertEquals(RouteKind.DPI_BYPASS, ytNorm.kind)
        assertEquals("split-midsld", ytNorm.dpiStrategy)

        // YouTube -> WL VPN server in WHITELIST mode (never DPI_BYPASS!)
        val ytWl = planner.decide("com.google.android.youtube", "www.youtube.com", "142.250.1.1", 443, "tcp", NetworkMode.WHITELIST, "cell", null, allServers)
        assertEquals(RouteKind.VPN, ytWl.kind)
        assertEquals("s3", ytWl.serverKey)

        // Gemini -> Gemini-tagged server
        val gem = planner.decide("com.google.android.apps.bard", "gemini.google.com", "142.250.2.2", 443, "tcp", NetworkMode.NORMAL, "wifi:home", null, allServers)
        assertEquals(RouteKind.VPN, gem.kind)
        assertEquals("s2", gem.serverKey)

        // Google app calling Gemini backend (robinfrontend-pa.googleapis.com) -> Gemini-tagged VPN server
        val gemFromGoogleApp = planner.decide("com.google.android.googlequicksearchbox", "robinfrontend-pa.googleapis.com", "142.250.2.3", 443, "tcp", NetworkMode.NORMAL, "wifi:home", null, allServers)
        assertEquals(RouteKind.VPN, gemFromGoogleApp.kind)
        assertEquals("s2", gemFromGoogleApp.serverKey)

        // YouTube on VPN keeps dropQuic = true so seek/resume stays on stable TCP HTTP/2
        assertEquals(true, ytWl.dropQuic)
    }

    @Test
    fun `prefers normal server over WL relay in normal mode`() {
        val scores = ScoreMatrix()
        val planner = RoutePlanner(scores, DpiStrategyManager())
        val now = 1_000_000L
        scores.reward("app.revanced.android.youtube", "s3", amount = 0.25, latencyMs = 376, whitelistVerified = true, nowMs = now)
        scores.penalize("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, "dpi-fail", nowMs = now)

        val dec = planner.decide("app.revanced.android.youtube", "www.youtube.com", "142.250.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi:home", null, allServers, now)
        assertEquals(RouteKind.VPN, dec.kind)
        assertEquals("s1", dec.serverKey)
        assertEquals(true, dec.dropQuic)
    }

    @Test
    fun `manual FORCE_DPI pauses cleanly during WHITELIST mode`() {
        val planner = RoutePlanner(ScoreMatrix(), DpiStrategyManager())
        val rule = AppRule("com.example.app", mode = AppRuleMode.FORCE_DPI)
        assertEquals(
            RouteKind.DPI_BYPASS,
            planner.decide("com.example.app", "example.com", "1.1.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi", rule, allServers).kind
        )
        val wlDec = planner.decide("com.example.app", "example.com", "1.1.1.1", 443, "tcp", NetworkMode.WHITELIST, "cell", rule, allServers)
        assertNotEquals(RouteKind.DPI_BYPASS, wlDec.kind)
        assertEquals(RouteKind.VPN, wlDec.kind)
        assertEquals("s3", wlDec.serverKey)
    }

    @Test
    fun `general app escalates DIRECT to DPI to VPN when penalized`() {
        val scores = ScoreMatrix()
        val planner = RoutePlanner(scores, DpiStrategyManager())
        val pkg = "com.example.news"
        val now = 1_000_000L

        assertEquals(RouteKind.DIRECT, planner.decide(pkg, "news.example", "8.8.8.8", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        scores.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, "timeout", nowMs = now)
        assertEquals(RouteKind.DPI_BYPASS, planner.decide(pkg, "news.example", "8.8.8.8", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        scores.penalize(pkg, ScoreMatrix.ROUTE_DPI, "rst", nowMs = now)
        assertEquals(RouteKind.VPN, planner.decide(pkg, "news.example", "8.8.8.8", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
    }

    @Test
    fun `routes AI, blocked sites, Telegram, NotebookLM to VPN while keeping Yandex RU direct`() {
        val planner = RoutePlanner(ScoreMatrix(), DpiStrategyManager())
        val now = 1_000_000L

        // AI & blocked domains inside Chrome/Firefox go straight to VPN
        assertEquals(RouteKind.VPN, planner.decide("com.android.chrome", "chatgpt.com", "172.64.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.VPN, planner.decide("org.mozilla.firefox", "rutracker.org", "172.67.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.VPN, planner.decide("org.mozilla.firefox", "www.instagram.com", "157.240.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        // RU sites inside the same browser stay DIRECT
        assertEquals(RouteKind.DIRECT, planner.decide("com.android.chrome", "ya.ru", "77.88.55.242", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        // Learned unknown blocked domain in browser switches only that domain to VPN
        planner.markAutoVpnDomain("sub.hiden.live", nowMs = now)
        assertEquals(RouteKind.VPN, planner.decide("org.mozilla.firefox", "api.hiden.live", "1.2.3.4", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.DIRECT, planner.decide("org.mozilla.firefox", "ok.example.org", "1.2.3.5", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        // WebRTC STUN / shared apex domains like google.com must NOT be promoted to VPN globally
        planner.markAutoVpnDomain("stun.l.google.com", nowMs = now)
        assertEquals(RouteKind.DIRECT, planner.decide("org.mozilla.firefox", "www.google.com", "142.250.1.2", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.DIRECT, planner.decide("org.mozilla.firefox", "stun.l.google.com", "142.250.1.3", 19302, "udp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        // Telegram & NotebookLM go straight to VPN; com.yandex.searchapp stays DIRECT
        assertEquals(RouteKind.VPN, planner.decide("org.telegram.messenger", "", "149.154.167.51", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.VPN, planner.decide("com.google.android.apps.labs.language.tailwind", "", "142.250.1.1", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
        assertEquals(RouteKind.DIRECT, planner.decide("com.yandex.searchapp", "", "77.88.55.80", 443, "tcp", NetworkMode.NORMAL, "wifi", null, allServers, now).kind)
    }

    @Test
    fun `only an ordinary application may go past the servers, and not when the user has picked one`() {
        val matrix = ScoreMatrix()
        val planner = RoutePlanner(matrix, DpiStrategyManager())
        fun route(pkg: String, domain: String = "", mode: NetworkMode = NetworkMode.NORMAL, rule: AppRuleMode? = null) =
            planner.decide(pkg, domain, "8.8.8.8", 5999, "tcp", mode, "cell", rule?.let { AppRule(pkg, it) }, allServers)
        val game = "com.some.game"
        for (route in listOf(ScoreMatrix.ROUTE_DIRECT, ScoreMatrix.ROUTE_DPI)) matrix.penalize(game, route, "blackhole", 0.3)
        val decision = route(game)
        assertEquals(RouteKind.VPN, decision.kind)
        assertEquals(true, decision.mayGoDirect)
        assertEquals(false, route(game, mode = NetworkMode.WHITELIST).mayGoDirect)
        assertEquals(false, route(game, domain = "chatgpt.com").mayGoDirect)
        assertEquals(false, route(game, rule = AppRuleMode.FORCE_VPN_AUTO).mayGoDirect)
        matrix.chosen = "s1"
        assertEquals(false, route(game).mayGoDirect)
    }
}
