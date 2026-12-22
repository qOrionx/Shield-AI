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
    private val proxyProtocols =
        setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "hysteria2", "wireguard", "socks", "http", "masque")
    /** Links of servers that the core has no protocol for: they are shown with the reason, not lost silently. */
    private val unknownLinks = Regex("""^(tuic|anytls|naive\+https|ssh|snell|juicity|mieru)://""", RegexOption.IGNORE_CASE)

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
            text.startsWith("hy2://") ||
            text.startsWith("wireguard://") || text.startsWith("wg://") ||
            text.startsWith("socks://") || text.startsWith("socks5://") ||
            unknownLinks.containsMatchIn(text)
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
                seen[key] = derive(ServerEntry(
                    key = key,
                    label = label,
                    protocol = protocol,
                    outboundJson = ob.toString(),
                    subscriptionId = subscriptionId
                ))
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
                line.startsWith("wireguard://") || line.startsWith("wg://") -> parseWireguard(line, subscriptionId)
                line.startsWith("socks://") || line.startsWith("socks5://") -> parseSocks(line, subscriptionId)
                unknownLinks.containsMatchIn(line) -> parseUnknown(line, subscriptionId)
                else -> null
            } ?: continue
            seen.putIfAbsent(entry.key, derive(entry))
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

    /** user, host, port and name of a link; java.net.URI refuses names with "_" and lists of ports. */
    private class Link(val user: String, val host: String, val port: Int, val params: Map<String, String>, val name: String)

    private fun link(raw: String, defaultPort: Int): Link? {
        val body = raw.substringAfter("://").substringBefore('#')
        val place = body.substringBefore('?').trimEnd('/').substringBefore('/')
        val at = place.lastIndexOf('@')
        val hostPort = place.substring(at + 1)
        val colon = hostPort.lastIndexOf(':').takeIf { it > hostPort.lastIndexOf(']') } ?: hostPort.length
        val host = hostPort.substring(0, colon).trim('[', ']').ifBlank { return null }
        val port = hostPort.substring(colon).drop(1).split(',', '-').first().ifBlank { "$defaultPort" }.toIntOrNull() ?: return null
        val name = urlDecode(raw.substringAfter('#', "")).ifBlank { "$host:$port" }
        return Link(if (at < 0) "" else urlDecode(place.substring(0, at).replace("+", "%2B")), host, port, parseQuery(body.substringAfter('?', "")), name)
    }

    /** The core reads the link itself: Hysteria has many ways to write one. */
    private fun parseHysteria2(rawUri: String, subscriptionId: String): ServerEntry? {
        val at = link(rawUri, 443) ?: return null
        val ob = buildJsonObject {
            put("protocol", "hysteria2")
            put("uri", rawUri)
        }
        return ServerEntry(serverKey(rawUri), at.name, "hysteria2", outboundJson = ob.toString(),
            subscriptionId = subscriptionId, address = at.host, port = at.port)
    }

    private fun parseWireguard(rawUri: String, subscriptionId: String): ServerEntry? {
        val at = link(rawUri, 51820) ?: return null
        fun get(vararg names: String) = names.firstNotNullOfOrNull { n -> at.params.entries.firstOrNull { it.key.equals(n, true) }?.value }?.ifBlank { null }
        val host = if (':' in at.host) "[${at.host}]" else at.host
        val ob = buildJsonObject {
            put("protocol", "wireguard")
            put("settings", buildJsonObject {
                put("secretKey", at.user.ifBlank { get("privatekey", "secretkey") ?: return null })
                put("address", buildJsonArray { (get("address", "ip") ?: "10.0.0.2/32").split(',').forEach { add(JsonPrimitive(it.trim())) } })
                put("peers", buildJsonArray {
                    add(buildJsonObject {
                        put("publicKey", get("publickey", "peer_public_key") ?: return null)
                        get("presharedkey", "psk")?.let { put("preSharedKey", it) }
                        put("endpoint", "$host:${at.port}")
                    })
                })
                get("mtu")?.toIntOrNull()?.let { put("mtu", it.coerceIn(1280, 1420)) }
                get("reserved")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.size == 3 }
                    ?.let { r -> put("reserved", buildJsonArray { r.forEach { add(JsonPrimitive(it)) } }) }
            })
        }
        return ServerEntry(serverKey(ob.toString()), at.name, "wireguard", outboundJson = ob.toString(),
            subscriptionId = subscriptionId, address = at.host, port = at.port)
    }

    private fun parseSocks(rawUri: String, subscriptionId: String): ServerEntry? {
        val at = link(rawUri, 1080) ?: return null
        val user = if (':' in at.user || at.user.isEmpty()) at.user else decodeBase64Safe(at.user) ?: at.user
        val ob = buildJsonObject {
            put("protocol", "socks")
            put("settings", buildJsonObject {
                put("servers", buildJsonArray {
                    add(buildJsonObject {
                        put("address", at.host)
                        put("port", at.port)
                        if (':' in user) put("users", buildJsonArray {
                            add(buildJsonObject {
                                put("user", user.substringBefore(':'))
                                put("pass", user.substringAfter(':'))
                            })
                        })
                    })
                })
            })
        }
        return ServerEntry(serverKey(ob.toString()), at.name, "socks", outboundJson = ob.toString(),
            subscriptionId = subscriptionId, address = at.host, port = at.port)
    }

    private fun parseUnknown(rawUri: String, subscriptionId: String): ServerEntry? {
        val at = link(rawUri, 443) ?: return null
        val protocol = rawUri.substringBefore("://").substringBefore('+').lowercase()
        return ServerEntry(serverKey(rawUri), at.name, protocol, outboundJson = buildJsonObject { put("protocol", protocol) }.toString(),
            subscriptionId = subscriptionId, address = at.host, port = at.port)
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
                params["pqv"]?.let { put("mldsa65Verify", it) }
            })
            "tls" -> put("tlsSettings", buildJsonObject {
                put("serverName", params["sni"] ?: defaultHost)
                params["fp"]?.let { put("fingerprint", it) }
                (params["pcs"] ?: params["pinSHA256"])?.let { put("pinnedPeerCertSha256", it) }
                if ((params["allowInsecure"] ?: params["insecure"]) in setOf("1", "true")) put("allowInsecure", true)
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
                put("serviceName", (params["serviceName"] ?: params["path"]).orEmpty())
                params["authority"]?.let { put("authority", it) }
                if (params["mode"] == "multi") put("multiMode", true)
            })
            "xhttp", "splithttp" -> put("xhttpSettings", buildJsonObject {
                put("path", params["path"] ?: "/")
                params["host"]?.let { put("host", it) }
                params["mode"]?.let { put("mode", it) }
                params["extra"]?.let { runCatching { json.parseToJsonElement(it) as JsonObject }.getOrNull() }?.let { put("extra", it) }
            })
            "tcp", "raw" -> if (params["headerType"] == "http") put("tcpSettings", buildJsonObject {
                put("header", buildJsonObject {
                    put("type", "http")
                    put("request", buildJsonObject {
                        put("path", buildJsonArray { add(JsonPrimitive(params["path"] ?: "/")) })
                        params["host"]?.let { h -> put("headers", buildJsonObject { put("Host", buildJsonArray { add(JsonPrimitive(h)) }) }) }
                    })
                })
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

    /** Fills in what follows from the settings of the server. Servers saved by older versions go through it too. */
    fun derive(s: ServerEntry): ServerEntry {
        val ob = runCatching { json.parseToJsonElement(s.outboundJson) as JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val stream = ob["streamSettings"] as? JsonObject
        fun word(o: JsonObject?, name: String) = (o?.get(name) as? JsonPrimitive)?.contentOrNull?.lowercase()?.ifBlank { null }
        val (address, port) = extractEndpoint(ob)
        val protocol = s.protocol.lowercase()
        val network = when (val n = word(stream, "network") ?: word(stream, "method") ?: "tcp") {
            "raw" -> "tcp"; "splithttp" -> "xhttp"; "mkcp" -> "kcp"; "h2" -> "http"; else -> n
        }
        val alpn = ((stream?.get("tlsSettings") as? JsonObject)?.get("alpn") as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull }
        val own = when (protocol) { "hysteria", "hysteria2" -> "hysteria2"; "wireguard", "masque" -> protocol; else -> null }
        val nameless = word(stream, "security") == "reality" && word(stream?.get("realitySettings") as? JsonObject, "serverName") == null
        val supported = protocol in proxyProtocols && !nameless
        return s.copy(
            address = address.ifBlank { s.address },
            port = if (address.isBlank()) s.port else port,
            tags = detectTags(s.label),
            kind = own ?: "$protocol/$network/${word(stream, "security") ?: "none"}",
            udp = own != null || network == "kcp" || network == "quic" || (network == "xhttp" && alpn == listOf("h3")),
            supported = supported,
            unsupportedReason = if (supported) "" else if (nameless) "в подписке нет имени сайта для Reality"
                else "ядро пока не умеет ${s.protocol.uppercase()}"
        )
    }

    /** "VLESS · Reality", "Hysteria 2": how the kind of a server is called on the screen. */
    fun kindName(s: ServerEntry): String {
        val parts = s.kind.split('/')
        val protocol = when (parts[0]) {
            "hysteria2" -> "Hysteria 2"; "wireguard" -> "WireGuard"; "shadowsocks" -> "Shadowsocks"; "trojan" -> "Trojan"
            "vmess" -> "VMess"; else -> parts[0].ifBlank { s.protocol }.uppercase()
        }
        val transport = when (val t = parts.getOrNull(1)) {
            null, "tcp" -> null; "grpc" -> "gRPC"; "ws" -> "WebSocket"; "httpupgrade" -> "HTTPUpgrade"; else -> t.uppercase()
        }
        val security = when (parts.getOrNull(2)) { "reality" -> "Reality"; "tls" -> "TLS"; else -> null }
        return listOfNotNull(protocol, transport, security).joinToString(" · ")
    }

    /** Xray writes a server either in a list or, since 2025, right in the settings. */
    private fun extractEndpoint(ob: JsonObject): Pair<String, Int> {
        val settings = ob["settings"] as? JsonObject ?: return "" to 0
        fun text(o: JsonObject, name: String) = (o[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val at = if (text(settings, "address").isNotBlank()) settings
            else listOf("vnext", "servers", "peers").firstNotNullOfOrNull { (settings[it] as? JsonArray)?.firstOrNull() as? JsonObject }
            ?: return "" to 0
        val endpoint = text(at, "endpoint")
        if (endpoint.isNotBlank()) return endpoint.substringBeforeLast(':').trim('[', ']') to (endpoint.substringAfterLast(':').toIntOrNull() ?: 0)
        return text(at, "address") to (text(at, "port").toIntOrNull() ?: 0)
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
