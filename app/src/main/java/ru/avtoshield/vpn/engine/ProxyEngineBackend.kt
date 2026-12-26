package ru.avtoshield.vpn.engine

import ru.avtoshield.vpn.model.AutoTuneResult
import ru.avtoshield.vpn.model.EngineBackendKind
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.ProbeResult

/**
 * Abstraction for the underlying proxy core (xray-core implemented now;
 * sing-box / hysteria2 pluggable later without touching Brain or UI).
 */
interface ProxyEngineBackend {
    val kind: EngineBackendKind
    val isAvailable: Boolean

    fun startEngine(): Result<Unit>
    fun stopEngine()
    fun upsertServer(key: String, outboundJson: String): Result<Unit>

    /** Changes the ways to a loaded server under its open connections; false when it has to be loaded again. */
    fun leadServer(key: String, outboundJson: String): Boolean = false

    /** The server through which this one is reached by now, empty - directly, null - it has no choice of ways. */
    fun wayOf(key: String): String? = null

    /** Whether sites answer over QUIC through this server. Takes up to several seconds. */
    fun passesQuic(key: String): Boolean = false

    /** Downloads up to two megabytes through the server: kilobits per second, 0 - nothing came, null - the user is downloading now. */
    fun measureSpeed(key: String): Int? = 0
    fun removeServer(key: String)
    fun loadedServers(): List<String>

    fun startTun(
        tunFd: Int,
        mtu: Int,
        localDns: String,
        remoteDns: String,
        networkId: String,
        mode: NetworkMode,
        defaultVpnKey: String,
        splitDns: Boolean,
        hasIpv6: Boolean = false,
        rootMode: Boolean = false,
        ownHosts: List<String> = emptyList(),
        quic: Boolean = true
    ): Result<Unit>

    fun updateTun(
        mode: NetworkMode,
        networkId: String,
        localDns: String,
        remoteDns: String,
        defaultVpnKey: String,
        splitDns: Boolean,
        hasIpv6: Boolean? = null,
        standby: List<String> = emptyList(),
        dropped: List<String> = emptyList(),
        ownHosts: List<String> = emptyList(),
        quic: Boolean = true,
        quiet: String = "",
        awake: Boolean = true
    )

    /** The addresses that accept a TCP connection, with the milliseconds it took. */
    fun openPorts(targets: Collection<Pair<String, Int>>, timeoutMs: Int = 2500): Map<Pair<String, Int>, Long>

    /** Milliseconds since real traffic last came back through the server, or null. */
    fun lastAnswerMs(key: String): Long?

    fun stopTun()

    fun probeUrl(request: ProbeRequest): ProbeResult
    fun autoTuneDpi(networkId: String, domain: String, port: Int = 443, timeoutMs: Int = 3500): AutoTuneResult
    fun setDpiStrategy(networkId: String, domain: String, strategy: String)
    fun listDpiPresets(): List<String>
}
