package ru.avtoshield.vpn.model

import kotlinx.serialization.Serializable

@Serializable
enum class RouteKind {
    DIRECT,
    DPI_BYPASS,
    VPN,
    BLOCK
}

@Serializable
enum class NetworkMode {
    NORMAL,
    WHITELIST
}

@Serializable
enum class ModeOverride {
    AUTO,
    FORCE_NORMAL,
    FORCE_WHITELIST
}

@Serializable
enum class AppRuleMode {
    AUTO,
    FORCE_DIRECT,
    FORCE_DPI,
    FORCE_VPN_AUTO,
    PIN_SERVER,
    BLOCK
}

@Serializable
enum class ServerTag {
    WHITELIST,
    GEMINI,
    YOUTUBE,
    AUTO,
    GAMING,
    BRIDGE
}

@Serializable
enum class EngineBackendKind {
    XRAY,
    SING_BOX,
    HYSTERIA2
}

@Serializable
data class ServerEntry(
    val key: String,
    val label: String,
    val protocol: String,
    val engine: EngineBackendKind = EngineBackendKind.XRAY,
    val outboundJson: String,
    val subscriptionId: String,
    val address: String = "",
    val port: Int = 0,
    val tags: Set<ServerTag> = emptySet(),
    val globalLatencyMs: Long = 0L,
    val lastGlobalOk: Long = 0L,
    val supported: Boolean = true,
    val unsupportedReason: String = "",
    /** Protocol, transport and protection, "vless/tcp/reality": networks block servers of one kind together. */
    val kind: String = "",
    /** Goes over UDP: there is no port to knock on before a real check. */
    val udp: Boolean = false
) {
    /** Its session does not depend on the address it comes from: the way to it may change under open connections. */
    val movable: Boolean get() = kind.startsWith("hysteria") || kind.startsWith("wireguard")
}

@Serializable
data class SubscriptionConfig(
    val id: String,
    val name: String,
    val url: String,
    val sendHwid: Boolean = true,
    val autoUpdateHours: Int = 6,
    val lastUpdatedMs: Long = 0L,
    val lastError: String = "",
    val serverCount: Int = 0,
    val enabled: Boolean = true,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L
) {
    /** The paid period or the traffic is over. The subscription stays and comes back by itself after renewal. */
    fun ended(nowMs: Long = System.currentTimeMillis()): Boolean =
        (expireEpochSec > 0 && nowMs / 1000 > expireEpochSec) || (totalBytes > 0 && uploadBytes + downloadBytes >= totalBytes)
}

@Serializable
data class ScoreRecord(
    val score: Double = 0.50,
    val success: Int = 0,
    val fail: Int = 0,
    val avgLatencyMs: Long = 0L,
    val lastOkMs: Long = 0L,
    val lastErr: String = "",
    val badUntilMs: Long = 0L,
    val uses: Int = 0,
    val whitelistVerified: Boolean = false
)

@Serializable
data class AppRule(
    val packageName: String,
    val mode: AppRuleMode = AppRuleMode.AUTO,
    val pinnedServerKey: String? = null,
    val customProbeDomains: List<String> = emptyList()
)

@Serializable
data class AppRuntimeState(
    val packageName: String,
    val appLabel: String = "",
    val currentRoute: RouteKind = RouteKind.DIRECT,
    val currentServerKey: String? = null,
    val currentDpiStrategy: String? = null,
    val score: Double = 0.50,
    val latencyMs: Long = 0,
    val healthOk: Boolean = true,
    val lastReason: String = "",
    val recentDomains: List<String> = emptyList(),
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val lastActiveMs: Long = 0L,
    val isSystem: Boolean = false
)

@Serializable
data class DpiStrategyRecord(
    val networkId: String,
    val domain: String,
    val strategy: String,
    val latencyMs: Long = 0L,
    val lastTestedMs: Long = 0L,
    val ok: Boolean = true
)

@Serializable
data class TelemetryEvent(
    val pkg: String = "",
    val domain: String = "",
    val dstIp: String = "",
    val dstPort: Int = 0,
    val proto: String = "tcp",
    val route: String = "DIRECT",
    val strategy: String = "",
    val outcome: String = "ok",
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val latencyMs: Long = 0L,
    val error: String = "",
    val ts: Long = 0L
)

@Serializable
data class RouteDecision(
    val kind: RouteKind,
    val serverKey: String = "",
    val dpiStrategy: String = "",
    val dropQuic: Boolean = false,
    /** Chosen by the user: the core must not replace this server on its own. */
    val pinned: Boolean = false,
    /** When no server gets an answer to a protocol that cannot be read (games, calls), it may go directly. */
    val mayGoDirect: Boolean = false
)

@Serializable
data class ProbeRequest(
    val mode: RouteKind,
    val serverKey: String = "",
    val strategy: String = "",
    val url: String,
    val timeoutMs: Int = 6000,
    val readBody: Boolean = false,
    val maxBytes: Int = 16384,
    val headers: Map<String, String> = emptyMap()
)

@Serializable
data class ProbeResult(
    val ok: Boolean = false,
    val statusCode: Int = 0,
    val latencyMs: Long = 0L,
    val rttMs: Long = 0L,
    val finalUrl: String = "",
    val bodySnippet: String = "",
    val regionBlocked: Boolean = false,
    val userInfo: String = "",
    val error: String = ""
)

@Serializable
data class AutoTuneResult(
    val domain: String = "",
    val bestStrategy: String = "",
    val bestLatencyMs: Long = 0L,
    val ok: Boolean = false,
    val candidates: List<StrategyTestInfo> = emptyList()
)

@Serializable
data class StrategyTestInfo(
    val strategy: String = "",
    val ok: Boolean = false,
    val latencyMs: Long = 0L,
    val error: String = ""
)

@Serializable
data class BrainLogEntry(
    val ts: Long,
    val level: String, // INFO, WARN, SWITCH, WL, DPI, ERROR
    val pkg: String = "",
    val message: String
)

enum class ThemeChoice { DARK, LIGHT, SYSTEM }

@Serializable
data class AppSettings(
    val smartSharing: Boolean = true,
    val guestSeeds: List<String> = emptyList(),
    val festiveHat: Boolean = true,
    val theme: ThemeChoice = ThemeChoice.DARK,
    val modeOverride: ModeOverride = ModeOverride.AUTO,
    val rootNfqwsEnabled: Boolean = false,
    val nfqwsBinaryPath: String = "/data/local/tmp/nfqws",
    val nfqwsExtraPortsUdp: String = "9000:16000,50000:50100",
    /** After a reboot the VPN comes back if it was on. Not the old name: there "off" was saved for everybody. */
    val startAfterBoot: Boolean = true,
    /** Root only: applications see an ordinary network, Android has no VPN. */
    val transparentMode: Boolean = false,
    val splitDnsEnabled: Boolean = true,
    /** QUIC (HTTP/3) goes through servers that pass datagrams, otherwise applications are told to take TCP. */
    val quicEnabled: Boolean = true,
    val localDns: String = "77.88.8.8",
    val remoteDns: String = "1.1.1.1",
    val ruProbeUrls: List<String> = listOf(
        "https://vk.com/",
        "https://www.gosuslugi.ru/",
        "https://ya.ru/",
        "https://max.ru/"
    ),
    val globalProbeUrls: List<String> = listOf(
        "https://connectivitycheck.gstatic.com/generate_204",
        "https://www.google.com/generate_204",
        "https://1.1.1.1/cdn-cgi/trace"
    ),
    val activeScanCooldownSec: Int = 180,
    /** The server chosen by the user, empty - the application chooses. */
    val chosenServer: String = ""
)

@Serializable
data class PersistedState(
    val subscriptions: List<SubscriptionConfig> = emptyList(),
    val servers: List<ServerEntry> = emptyList(),
    val rules: Map<String, AppRule> = emptyMap(),
    val scores: Map<String, Map<String, ScoreRecord>> = emptyMap(),
    val dpiStrategies: Map<String, DpiStrategyRecord> = emptyMap(),
    val settings: AppSettings = AppSettings(),
    /** Servers that worked last time, by network. */
    val lastGood: Map<String, List<String>> = emptyMap(),
    /** When all servers were checked last, by network. */
    val checkedAt: Map<String, Long> = emptyMap()
)
