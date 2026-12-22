package ru.avtoshield.vpn.subscription

import android.os.Build
import ru.avtoshield.vpn.engine.ProxyEngineBackend
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.SubscriptionConfig

class SubscriptionUpdater(
    private val backend: ProxyEngineBackend,
    private val deviceIdProvider: () -> String,
    private val log: (String, String) -> Unit
) {
    fun fetch(sub: SubscriptionConfig, defaultVpnKey: String, vpnFirst: Boolean = false): SubscriptionFetcher.FetchResult {
        log("INFO", "Обновление подписки")

        // With whitelists on the provider's site is hardly reachable directly: do not wait for a certain timeout.
        val vpnReady = defaultVpnKey.isNotBlank() && backend.isAvailable
        if (vpnFirst && vpnReady) throughVpn(sub, defaultVpnKey)?.let { return it }
        var result = SubscriptionFetcher.fetchDirect(sub, deviceIdProvider())
        if (!result.ok && vpnReady && !vpnFirst) {
            log("WARN", "Не удалось обновить напрямую. Пробую через VPN.")
            throughVpn(sub, defaultVpnKey)?.let { result = it }
        }
        return result
    }

    private fun throughVpn(sub: SubscriptionConfig, key: String): SubscriptionFetcher.FetchResult? {
        val headers = buildMap {
            put("User-Agent", "Happ/2.0")
            put("Accept", "*/*")
            if (sub.sendHwid) {
                put("x-hwid", SubscriptionFetcher.computeHwid(deviceIdProvider(), sub.id))
                put("x-device-os", "Android")
                put("x-ver-os", Build.VERSION.RELEASE ?: "14")
                put("x-device-model", Build.MODEL ?: "Android")
            }
        }
        val pr = backend.probeUrl(
            ProbeRequest(
                mode = RouteKind.VPN, serverKey = key, url = sub.url, timeoutMs = 15000,
                readBody = true, maxBytes = 8 * 1024 * 1024, headers = headers
            )
        )
        if (!pr.ok || pr.bodySnippet.isBlank()) return null
        val parsed = SubscriptionParser.parse(pr.bodySnippet, sub.id)
        if (parsed.servers.isEmpty()) return null
        val info = SubscriptionFetcher.parseUserInfo(pr.userInfo)
        // Without the header keep what is already known about the paid period.
        val known = pr.userInfo.isNotBlank()
        return SubscriptionFetcher.FetchResult(
            ok = true, servers = parsed.servers,
            uploadBytes = if (known) info.upload else sub.uploadBytes,
            downloadBytes = if (known) info.download else sub.downloadBytes,
            totalBytes = if (known) info.total else sub.totalBytes,
            expireEpochSec = if (known) info.expire else sub.expireEpochSec
        )
    }
}
