package ru.avtoshield.vpn.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ru.avtoshield.vpn.model.AutoTuneResult
import ru.avtoshield.vpn.model.EngineBackendKind
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.ProbeResult
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.TelemetryEvent

/**
 * JNI bridge to the in-process Rust core (core-rs) (libavtoshield.so + libavtoshield_jni.so).
 */
class GoCoreNative : ProxyEngineBackend {

    interface HostCallbacks {
        fun protectFd(fd: Int): Boolean
        fun resolveApp(proto: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): String
        fun selectRoute(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): RouteDecision
        fun onTelemetry(events: List<TelemetryEvent>)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val loaded: Boolean = try {
            System.loadLibrary("avtoshield")
            System.loadLibrary("avtoshield_jni")
            true
        } catch (_: Throwable) {
            false
        }
    }

    override val kind: EngineBackendKind = EngineBackendKind.XRAY
    override val isAvailable: Boolean = loaded

    @Volatile
    private var callbacks: HostCallbacks? = null

    private external fun nativeRegister()
    private external fun nativeCommand(cmdJson: String): String

    private var registered = false

    @Synchronized
    fun registerCallbacks(host: HostCallbacks) {
        callbacks = host
        if (loaded && !registered) {
            nativeRegister()
            registered = true
        }
    }

    // Invoked by jni_bridge.c
    @Suppress("unused")
    fun onProtectFd(fd: Int): Boolean {
        return callbacks?.protectFd(fd) ?: true
    }

    // Invoked by jni_bridge.c
    @Suppress("unused")
    fun onResolveApp(proto: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): String {
        return callbacks?.resolveApp(proto, srcIp, srcPort, dstIp, dstPort).orEmpty()
    }

    // Invoked by jni_bridge.c
    @Suppress("unused")
    fun onSelectRoute(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): String {
        val decision = callbacks?.selectRoute(pkg, domain, dstIp, dstPort, proto)
            ?: RouteDecision(RouteKind.BLOCK)
        // Called for every connection, hence a plain string; parsed by protocol.ParseRoute.
        val flags = (if (decision.dropQuic) "q" else "") + (if (decision.pinned) "p" else "") +
            (if (decision.mayGoDirect) "d" else "")
        return "${decision.kind.name}|${decision.serverKey}|${decision.dpiStrategy}|$flags"
    }

    // Invoked by jni_bridge.c
    @Suppress("unused")
    fun onTelemetryBatch(jsonBatch: String) {
        try {
            val events = json.decodeFromString<List<TelemetryEvent>>(jsonBatch)
            callbacks?.onTelemetry(events)
        } catch (_: Exception) {
        }
    }

    private fun exec(cmd: String, payload: JsonElement? = null): Result<JsonElement?> {
        if (!loaded) return Result.failure(IllegalStateException("Нативное ядро libavtoshield.so не загружено"))
        val envelope = buildJsonObject {
            put("cmd", cmd)
            if (payload != null) put("payload", payload)
        }
        return try {
            val rawResp = nativeCommand(envelope.toString())
            val obj = json.parseToJsonElement(rawResp).jsonObject
            val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
            if (ok) {
                Result.success(obj["data"])
            } else {
                Result.failure(RuntimeException(obj["error"]?.jsonPrimitive?.contentOrNull ?: "core error"))
            }
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    override fun startEngine(): Result<Unit> {
        return exec("start_engine", buildJsonObject { put("engine", "xray") }).map { }
    }

    override fun stopEngine() {
        exec("stop_engine")
    }

    override fun leadServer(key: String, outboundJson: String): Boolean {
        val outbound = runCatching { json.parseToJsonElement(outboundJson) }.getOrNull() ?: return false
        val data = exec("lead_server", buildJsonObject { put("key", key); put("outbound", outbound) }).getOrNull()
        return data?.jsonObject?.get("led")?.jsonPrimitive?.booleanOrNull == true
    }

    override fun wayOf(key: String): String? =
        exec("way", buildJsonObject { put("key", key) }).getOrNull()?.jsonObject?.get("way")?.jsonPrimitive?.contentOrNull

    override fun passesQuic(key: String): Boolean =
        exec("quic_passes", buildJsonObject { put("key", key) }).getOrNull()?.jsonObject?.get("passes")?.jsonPrimitive?.booleanOrNull == true

    override fun measureSpeed(key: String): Int? {
        val data = exec("speed", buildJsonObject {
            put("key", key)
            put("maxBytes", 2_000_000)
            put("millis", 2000)
            put("urls", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("https://speed.cloudflare.com/__down?bytes=2000000"))
                add(kotlinx.serialization.json.JsonPrimitive("https://dl.google.com/android/repository/platform-tools-latest-linux.zip"))
            })
        }).getOrNull() as? JsonObject ?: return 0
        if (data["busy"]?.jsonPrimitive?.booleanOrNull == true) return null
        return data["kbps"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
    }

    override fun upsertServer(key: String, outboundJson: String): Result<Unit> {
        val obElem = try {
            json.parseToJsonElement(outboundJson)
        } catch (e: Exception) {
            return Result.failure(e)
        }
        return exec("upsert_server", buildJsonObject {
            put("key", key)
            put("outbound", obElem)
        }).map { }
    }

    override fun removeServer(key: String) {
        exec("remove_server", buildJsonObject { put("key", key) })
    }

    override fun loadedServers(): List<String> {
        val data = exec("loaded_servers").getOrNull() ?: return emptyList()
        return try {
            data.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun startTun(
        tunFd: Int,
        mtu: Int,
        localDns: String,
        remoteDns: String,
        networkId: String,
        mode: NetworkMode,
        defaultVpnKey: String,
        splitDns: Boolean,
        hasIpv6: Boolean,
        rootMode: Boolean,
        ownHosts: List<String>,
        quic: Boolean
    ): Result<Unit> {
        val payload = buildJsonObject {
            put("tunFd", tunFd)
            put("mtu", mtu)
            put("localDns", localDns)
            put("remoteDns", remoteDns)
            put("networkId", networkId)
            put("splitDns", splitDns)
            put("mode", mode.name)
            put("defaultVpnKey", defaultVpnKey)
            put("hasIpv6", hasIpv6)
            put("rootMode", rootMode)
            put("ownHosts", json.encodeToJsonElement(ownHosts))
            put("quic", quic)
        }
        return exec("start_tun", payload).map { }
    }

    override fun updateTun(
        mode: NetworkMode,
        networkId: String,
        localDns: String,
        remoteDns: String,
        defaultVpnKey: String,
        splitDns: Boolean,
        hasIpv6: Boolean?,
        standby: List<String>,
        dropped: List<String>,
        ownHosts: List<String>,
        quic: Boolean,
        quiet: String,
        awake: Boolean
    ) {
        val payload = buildJsonObject {
            put("splitDns", splitDns)
            put("mode", mode.name)
            put("networkId", networkId)
            put("localDns", localDns)
            put("remoteDns", remoteDns)
            put("defaultVpnKey", defaultVpnKey)
            if (hasIpv6 != null) put("hasIpv6", hasIpv6)
            put("standby", json.encodeToJsonElement(standby))
            put("dropped", json.encodeToJsonElement(dropped))
            put("ownHosts", json.encodeToJsonElement(ownHosts))
            put("quic", quic)
            put("quiet", quiet)
            put("awake", awake)
        }
        exec("update_tun", payload)
    }

    override fun openPorts(targets: Collection<Pair<String, Int>>, timeoutMs: Int): Map<Pair<String, Int>, Long> {
        val list = targets.toList()
        val data = exec("open_ports", buildJsonObject {
            put("hosts", json.encodeToJsonElement(list.map { it.first }))
            put("ports", json.encodeToJsonElement(list.map { it.second }))
            put("timeoutMs", timeoutMs)
        }).getOrNull() ?: return emptyMap()
        return data.jsonArray.map { it.jsonPrimitive.content.toLong() }.zip(list).filter { it.first >= 0 }.associate { (ms, target) -> target to ms }
    }

    override fun lastAnswerMs(key: String): Long? =
        exec("last_answer", buildJsonObject { put("key", key) }).getOrNull()?.jsonPrimitive?.content?.toLongOrNull()?.takeIf { it >= 0 }

    fun detach(host: HostCallbacks) {
        if (callbacks === host) callbacks = null
    }

    fun traffic(): Pair<Long, Long> {
        val data = exec("traffic").getOrNull() as? JsonObject ?: return 0L to 0L
        fun bytes(name: String) = data[name]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        return bytes("rx") to bytes("tx")
    }

    fun share(address: String, password: String, key: String) =
        exec("share", buildJsonObject {
            put("address", address)
            put("password", password)
            put("key", key)
        }).isSuccess

    fun gateway(ip: String, keys: List<String>, seeds: List<String>): List<String> {
        val result = exec("gateway", buildJsonObject {
            put("address", ip)
            put("keys", json.encodeToJsonElement(keys))
            put("seeds", json.encodeToJsonElement(seeds))
        }).getOrNull() ?: return emptyList()
        return result.jsonArray.map { it.jsonPrimitive.content }
    }

    fun guestTraffic() = exec("guest_stats").getOrNull()?.jsonArray?.map { entry ->
        (entry as? JsonObject)?.values?.sumOf { it.jsonPrimitive.content.toLongOrNull() ?: 0L } ?: 0L
    }.orEmpty()

    fun unshare() { exec("unshare") }

    override fun stopTun() {
        exec("stop_tun")
    }

    override fun probeUrl(request: ProbeRequest): ProbeResult {
        val payload = json.parseToJsonElement(json.encodeToString(ProbeRequest.serializer(), request))
        val data = exec("probe_url", payload).getOrElse {
            return ProbeResult(ok = false, error = it.message ?: "probe failed")
        } ?: return ProbeResult(ok = false, error = "empty response")
        return try {
            json.decodeFromJsonElement(ProbeResult.serializer(), data)
        } catch (e: Exception) {
            ProbeResult(ok = false, error = e.message ?: "decode error")
        }
    }

    override fun autoTuneDpi(networkId: String, domain: String, port: Int, timeoutMs: Int): AutoTuneResult {
        val payload = buildJsonObject {
            put("networkId", networkId)
            put("domain", domain)
            put("port", port)
            put("timeoutMs", timeoutMs)
        }
        val data = exec("autotune_dpi", payload).getOrNull() ?: return AutoTuneResult(domain = domain, ok = false)
        return try {
            json.decodeFromJsonElement(AutoTuneResult.serializer(), data)
        } catch (_: Exception) {
            AutoTuneResult(domain = domain, ok = false)
        }
    }

    override fun setDpiStrategy(networkId: String, domain: String, strategy: String) {
        exec("set_dpi_strategy", buildJsonObject {
            put("networkId", networkId)
            put("domain", domain)
            put("strategy", strategy)
        })
    }

    override fun listDpiPresets(): List<String> {
        val data = exec("list_dpi_presets").getOrNull() ?: return emptyList()
        return try {
            data.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
