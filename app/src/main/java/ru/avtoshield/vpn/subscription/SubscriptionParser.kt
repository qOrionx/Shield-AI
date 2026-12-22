package ru.avtoshield.vpn.subscription

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ru.avtoshield.vpn.model.EngineBackendKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Universal parser supporting:
 * 1. Happ / Xray JSON arrays ([{outbounds: [...], remarks: "..."}])
 * 2. Plaintext or Base64 URI lists (vless://, vmess://, trojan://, ss://, hysteria2:// / hy2://)
 * 3. Single share link
 */
object SubscriptionParser {

    private val json = Json { ignoreUnknownKeys = true }
    private val proxyProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "hysteria2")

    data class ParseOutcome(
        val servers: List<ServerEntry>,
        val notice: String = "",
        val hwidRequired: Boolean = false
    )

    fun parse(rawContent: String, subscriptionId: String): ParseOutcome {
        return try {
            parseContent(rawContent, subscriptionId)
        } catch (_: IllegalArgumentException) {
            ParseOutcome(emptyList(), "Некорректный формат подписки")
        }
    }

    private fun parseContent(rawContent: String, subscriptionId: String): ParseOutcome {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return ParseOutcome(emptyList(), "Пустой ответ подписки")

        // Case 1: Happ / Xray JSON array
        if (trimmed.startsWith("[")) {
            return parseHappJsonArray(trimmed, subscriptionId)
        }

        // Case 2: Single Xray JSON object with outbounds
        if (trimmed.startsWith("{") && trimmed.contains("\"outbounds\"")) {
            return parseHappJsonArray("[$trimmed]", subscriptionId)
        }

        // Case 3: Plaintext URI list
        val decoded = if (looksLikeUriList(trimmed)) {
            trimmed
        } else {
            decodeBase64Safe(trimmed) ?: trimmed
        }

        return parseUriLines(decoded, subscriptionId)
    }

    private fun looksLikeUriList(text: String): Boolean {
        return text.startsWith("vless://") ||
            text.startsWith("vmess://") ||
            text.startsWith("trojan://") ||
            text.startsWith("ss://") ||
            text.startsWith("hysteria2://") ||
            text.startsWith("hy2://")
    }

    private fun parseHappJsonArray(raw: String, subscriptionId: String): ParseOutcome {
        val root = try {
            json.parseToJsonElement(raw).jsonArray
        } catch (e: Exception) {
            return ParseOutcome(emptyList(), "Некорректный JSON")
        }

        val seen = linkedMapOf<String, ServerEntry>()
        for (elem in root) {
            val cfg = elem as? JsonObject ?: continue
            val remark = (cfg["remarks"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val outbounds = cfg["outbounds"] as? JsonArray ?: continue
            var idx = 0
            for (obElem in outbounds) {
                val ob = obElem as? JsonObject ?: continue
                val protocol = (ob["protocol"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
                if (protocol !in proxyProtocols) continue
                idx++
                val key = serverKey(ob.toString())
                val rawLabel = remark.ifBlank { "server-$key" }
                val label = if (idx > 1) "$rawLabel #$idx" else rawLabel
                val (addr, port) = extractEndpoint(ob, protocol)
                val engine = if (protocol == "hysteria" || protocol == "hysteria2") {
                    EngineBackendKind.HYSTERIA2
                } else {
                    EngineBackendKind.XRAY
                }
                val supported = engine == EngineBackendKind.XRAY
                val existing = seen[key]
                if (existing != null) {
                    // Prefer descriptive non-"Авто" label when duplicate outbound appears.
                    if ((existing.label.contains("Авто") || existing.label.contains("Турбо")) &&
                        !label.contains("Авто") && !label.contains("Турбо")
                    ) {
                        seen[key] = existing.copy(label = label, tags = detectTags(label))
                    }
                    continue
                }
                seen[key] = ServerEntry(
                    key = key,
                    label = label,
                    protocol = protocol,
                    engine = engine,
                    outboundJson = ob.toString(),
                    subscriptionId = subscriptionId,
                    address = addr,
                    port = port,
                    tags = detectTags(label),
                    supported = supported,
                    unsupportedReason = if (supported) "" else "Требуется адаптер Hysteria2/sing-box"
                )
            }
        }
        return ParseOutcome(seen.values.toList())
    }

    private fun parseUriLines(text: String, subscriptionId: String): ParseOutcome {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val seen = linkedMapOf<String, ServerEntry>()
        var hwidRequired = false
        var notice = ""

        for (line in lines) {
            if (line.contains("0.0.0.0:1") || line.contains("00000000-0000-0000-0000-000000000000")) {
                val decodedFrag = urlDecode(line.substringAfter('#', ""))
                if (decodedFrag.contains("HWID", ignoreCase = true)) {
                    hwidRequired = true
                }
                notice = decodedFrag.ifBlank { "Подписка вернула заглушку вместо серверов" }
                continue
            }
            val entry = when {
                line.startsWith("vless://") -> parseVless(line, subscriptionId)
                line.startsWith("vmess://") -> parseVmess(line, subscriptionId)
                line.startsWith("trojan://") -> parseTrojan(line, subscriptionId)
                line.startsWith("ss://") -> parseShadowsocks(line, subscriptionId)
                line.startsWith("hysteria2://") || line.startsWith("hy2://") -> parseHysteria2(line, subscriptionId)
                else -> null
            } ?: continue
            seen.putIfAbsent(entry.key, entry)
        }
        return ParseOutcome(seen.values.toList(), notice = notice, hwidRequired = hwidRequired)
    }

    private fun parseVless(rawUri: String, subscriptionId: String): ServerEntry? {
        val uri = try { URI(rawUri) } catch (_: Exception) { return null }
        val uuid = uri.userInfo ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQuery(uri.rawQuery)
        val remark = urlDecode(uri.rawFragment.orEmpty()).ifBlank { "$host:$port" }

        val security = params["security"]?.lowercase() ?: "none"
        val network = params["type"]?.lowercase() ?: "tcp"
        val flow = params["flow"].orEmpty()
        val encryption = params["encryption"].orEmpty().ifBlank { "none" }

        val ob = buildJsonObject {
            put("protocol", "vless")
            put("settings", buildJsonObject {
                put("vnext", buildJsonArray {
                    add(buildJsonObject {
                        put("address", host)
                        put("port", port)
                        put("users", buildJsonArray {
                            add(buildJsonObject {
                                put("id", uuid)
                                put("encryption", encryption)
                                if (flow.isNotEmpty()) put("flow", flow)
                            })
                        })
                    })
                })
            })
            put("streamSettings", buildStreamSettings(network, security, params, host))
        }
        return ServerEntry(
            key = serverKey(ob.toString()),
            label = remark,
            protocol = "vless",
            engine = EngineBackendKind.XRAY,
            outboundJson = ob.toString(),
            subscriptionId = subscriptionId,
            address = host,
            port = port,
            tags = detectTags(remark)
        )
    }

    private fun parseVmess(rawUri: String, subscriptionId: String): ServerEntry? {
        val b64 = rawUri.removePrefix("vmess://").substringBefore('#').trim()
        val decoded = decodeBase64Safe(b64) ?: return null
        val obj = try { json.parseToJsonElement(decoded).jsonObject } catch (_: Exception) { return null }
        val host = obj["add"]?.jsonPrimitive?.contentOrNull ?: return null
        val port = obj["port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return null
        val uuid = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val aid = obj["aid"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val scy = obj["scy"]?.jsonPrimitive?.contentOrNull?.ifBlank { "auto" } ?: "auto"
        val netType = obj["net"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "tcp"
        val tls = obj["tls"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val remark = obj["ps"]?.jsonPrimitive?.contentOrNull?.ifBlank { "$host:$port" } ?: "$host:$port"
        val params = buildMap {
            obj["sni"]?.jsonPrimitive?.contentOrNull?.let { put("sni", it) }
            obj["host"]?.jsonPrimitive?.contentOrNull?.let { put("host", it) }
            obj["path"]?.jsonPrimitive?.contentOrNull?.let { put("path", it) }
            obj["fp"]?.jsonPrimitive?.contentOrNull?.let { put("fp", it) }
        }
        val ob = buildJsonObject {
            put("protocol", "vmess")
            put("settings", buildJsonObject {
                put("vnext", buildJsonArray {
                    add(buildJsonObject {
                        put("address", host)
                        put("port", port)
                        put("users", buildJsonArray {
                            add(buildJsonObject {
                                put("id", uuid)
                                put("alterId", aid)
                                put("security", scy)
                            })
                        })
                    })
                })
            })
            put("streamSettings", buildStreamSettings(netType, if (tls == "tls") "tls" else "none", params, host))
        }
        return ServerEntry(
            key = serverKey(ob.toString()),
            label = remark,
            protocol = "vmess",
            engine = EngineBackendKind.XRAY,
            outboundJson = ob.toString(),
            subscriptionId = subscriptionId,
            address = host,
            port = port,
            tags = detectTags(remark)
        )
    }

    private fun parseTrojan(rawUri: String, subscriptionId: String): ServerEntry? {
        val uri = try { URI(rawUri) } catch (_: Exception) { return null }
        val password = uri.userInfo ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQuery(uri.rawQuery)
        val remark = urlDecode(uri.rawFragment.orEmpty()).ifBlank { "$host:$port" }
        val security = params["security"]?.lowercase() ?: "tls"
        val network = params["type"]?.lowercase() ?: "tcp"

        val ob = buildJsonObject {
            put("protocol", "trojan")
            put("settings", buildJsonObject {
                put("servers", buildJsonArray {
                    add(buildJsonObject {
                        put("address", host)
                        put("port", port)
                        put("password", password)
                    })
                })
            })
            put("streamSettings", buildStreamSettings(network, security, params, host))
        }
        return ServerEntry(
            key = serverKey(ob.toString()),
            label = remark,
            protocol = "trojan",
            engine = EngineBackendKind.XRAY,
            outboundJson = ob.toString(),
            subscriptionId = subscriptionId,
            address = host,
            port = port,
            tags = detectTags(remark)
        )
    }

    private fun parseShadowsocks(rawUri: String, subscriptionId: String): ServerEntry? {
        val body = rawUri.removePrefix("ss://")
        val remark = urlDecode(body.substringAfter('#', "")).trim()
        val mainPart = body.substringBefore('#').substringBefore('?')
        val atIdx = mainPart.lastIndexOf('@')
        if (atIdx < 0) return null
        val userPart = mainPart.substring(0, atIdx)
        val hostPort = mainPart.substring(atIdx + 1)
        val decodedUser = if (userPart.contains(':')) userPart else decodeBase64Safe(userPart) ?: return null
        val colon = decodedUser.indexOf(':')
        if (colon <= 0) return null
        val method = decodedUser.substring(0, colon)
        val password = decodedUser.substring(colon + 1)

        val hpColon = hostPort.lastIndexOf(':')
        if (hpColon <= 0) return null
        val host = hostPort.substring(0, hpColon).trim('[', ']')
        val port = hostPort.substring(hpColon + 1).toIntOrNull() ?: return null
        val label = remark.ifBlank { "$host:$port" }

        val ob = buildJsonObject {
            put("protocol", "shadowsocks")
            put("settings", buildJsonObject {
                put("servers", buildJsonArray {
                    add(buildJsonObject {
                        put("address", host)
                        put("port", port)
                        put("method", method)
                        put("password", password)
                    })
                })
            })
        }
        return ServerEntry(
            key = serverKey(ob.toString()),
            label = label,
            protocol = "shadowsocks",
            engine = EngineBackendKind.XRAY,
            outboundJson = ob.toString(),
            subscriptionId = subscriptionId,
            address = host,
            port = port,
            tags = detectTags(label)
        )
    }

    private fun parseHysteria2(rawUri: String, subscriptionId: String): ServerEntry? {
        val normalized = rawUri.replaceFirst("hy2://", "hysteria2://")
        val uri = try { URI(normalized) } catch (_: Exception) { return null }
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val remark = urlDecode(uri.rawFragment.orEmpty()).ifBlank { "$host:$port" }
        val ob = buildJsonObject {
            put("protocol", "hysteria2")
            put("uri", rawUri)
        }
        return ServerEntry(
            key = serverKey(rawUri),
            label = remark,
            protocol = "hysteria2",
            engine = EngineBackendKind.HYSTERIA2,
            outboundJson = ob.toString(),
            subscriptionId = subscriptionId,
            address = host,
            port = port,
            tags = detectTags(remark),
            supported = false,
            unsupportedReason = "Готово к подключению адаптера Hysteria2/sing-box"
        )
    }

    private fun buildStreamSettings(
        network: String,
        security: String,
        params: Map<String, String>,
        defaultHost: String
    ): JsonObject = buildJsonObject {
        put("network", network)
        put("security", security)
        when (security) {
            "reality" -> put("realitySettings", buildJsonObject {
                put("serverName", params["sni"] ?: defaultHost)
                put("fingerprint", params["fp"] ?: "chrome")
                put("publicKey", params["pbk"].orEmpty())
                put("shortId", params["sid"].orEmpty())
                params["spx"]?.let { put("spiderX", it) }
            })
            "tls" -> put("tlsSettings", buildJsonObject {
                put("serverName", params["sni"] ?: defaultHost)
                params["fp"]?.let { put("fingerprint", it) }
                params["alpn"]?.let { alpn ->
                    put("alpn", buildJsonArray {
                        alpn.split(',').filter { it.isNotBlank() }.forEach { add(JsonPrimitive(it.trim())) }
                    })
                }
            })
        }
        when (network) {
            "ws" -> put("wsSettings", buildJsonObject {
                put("path", params["path"] ?: "/")
                params["host"]?.let { h ->
                    put("headers", buildJsonObject { put("Host", h) })
                }
            })
            "grpc" -> put("grpcSettings", buildJsonObject {
                put("serviceName", params["serviceName"].orEmpty())
            })
            "xhttp", "splithttp" -> put("xhttpSettings", buildJsonObject {
                put("path", params["path"] ?: "/")
                params["host"]?.let { put("host", it) }
                params["mode"]?.let { put("mode", it) }
            })
            "httpupgrade" -> put("httpupgradeSettings", buildJsonObject {
                put("path", params["path"] ?: "/")
                params["host"]?.let { put("host", it) }
            })
        }
    }

    private val bridgeLabel = Regex("""(?<!\p{L})(мост(ы|а|ом)?|bridge|relay)(?!\p{L})""")
    private val whitelistLabel =
        Regex("""бел(ый|ые|ых|ого|ым)\s+(спис|интернет)|white\s*-?list|(?<![\p{L}\d])(wl|бс|lte|обход)(?![\p{L}])""")

    fun detectTags(label: String): Set<ServerTag> {
        val low = label.lowercase()
        val tags = mutableSetOf<ServerTag>()
        // Providers name these servers differently: "Обход белых списков", "БС", "WL", "LTE №12", "Мобильный".
        if (whitelistLabel.containsMatchIn(low)) {
            tags += ServerTag.WHITELIST
        }
        // "Bridge": the entry point is inside the country and forwards abroad.
        if (bridgeLabel.containsMatchIn(low)) tags += ServerTag.BRIDGE
        if (low.contains("gemini") || low.contains("джимини")) tags += ServerTag.GEMINI
        if (low.contains("youtube") || low.contains("ютуб")) tags += ServerTag.YOUTUBE
        if (low.contains("авто") || low.contains("auto")) tags += ServerTag.AUTO
        if (low.contains("game") || low.contains("игр")) tags += ServerTag.GAMING
        return tags
    }

    private fun extractEndpoint(ob: JsonObject, protocol: String): Pair<String, Int> {
        val settings = ob["settings"] as? JsonObject ?: return "" to 0
        val arr: JsonArray? = when (protocol) {
            "vless", "vmess" -> settings["vnext"] as? JsonArray
            "trojan", "shadowsocks", "hysteria", "hysteria2" -> settings["servers"] as? JsonArray
            else -> null
        }
        val first = arr?.firstOrNull() as? JsonObject ?: return "" to 0
        val addr = (first["address"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val port = (first["port"] as? JsonPrimitive)?.intOrNull ?: 0
        return addr to port
    }

    fun serverKey(canonical: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) null else urlDecode(pair.substring(0, eq)) to urlDecode(pair.substring(eq + 1))
        }.toMap()
    }

    private fun urlDecode(s: String): String {
        return try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }
    }

    private fun decodeBase64Safe(input: String): String? {
        val clean = input.replace("\\s".toRegex(), "")
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        return try {
            String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            try {
                String(Base64.getUrlDecoder().decode(padded), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }
}
