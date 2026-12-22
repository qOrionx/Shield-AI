package ru.avtoshield.vpn.subscription

import android.os.Build
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.SubscriptionConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Fetches subscriptions with optional x-hwid header and User-Agent fallback.
 * If direct fetch fails, callers can supply a fallback fetcher running via a working VPN outbound.
 */
object SubscriptionFetcher {

    private val userAgents = listOf("Happ/2.0", "v2rayNG/1.8.5", "clash.meta", "Happ")

    data class FetchResult(
        val ok: Boolean,
        val servers: List<ServerEntry> = emptyList(),
        val error: String = "",
        val uploadBytes: Long = 0L,
        val downloadBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val expireEpochSec: Long = 0L
    )

    fun computeHwid(seed: String, subId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("avtoshield:$seed:$subId".toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun subscriptionId(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.trim().toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(8)

    /** Says why there are no servers in words that tell what to do. The provider's own notice is the most exact. */
    internal fun explain(code: Int, parsed: SubscriptionParser.ParseOutcome?, limitReached: Boolean, hwidSent: Boolean): String = when {
        limitReached -> "Достигнут лимит устройств на этой подписке. Уберите лишнее устройство в кабинете провайдера и обновите."
        code == 401 || code == 403 || code == 404 || code == 410 ->
            "Провайдер не принял ссылку (ответ $code). Проверьте, что она скопирована целиком и подписка не отключена."
        code == 429 -> "Провайдер просит подождать: слишком много запросов. Обновите через несколько минут."
        code !in 200..299 -> "Сайт провайдера временно не работает (ответ $code). Обновите позже."
        parsed == null -> "В ответе не найдено ни одного сервера"
        parsed.hwidRequired && !hwidSent -> "Провайдер просит ID устройства: включите переключатель у этой подписки."
        parsed.notice.isNotBlank() -> "Провайдер ответил: ${parsed.notice.take(120)}"
        else -> "По ссылке нет серверов. Проверьте, что скопирована именно ссылка на подписку."
    }

    private fun limitReached(conn: HttpURLConnection) =
        listOf("x-hwid-max-devices-reached", "x-hwid-limit").any { conn.getHeaderField(it).equals("true", ignoreCase = true) }

    fun fetchDirect(sub: SubscriptionConfig, deviceId: String, timeoutMs: Int = 15000): FetchResult {
        val hwid = computeHwid(deviceId, sub.id)
        var lastError = "Неизвестная ошибка"

        for (ua in userAgents) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(sub.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9")
                    if (sub.sendHwid) {
                        setRequestProperty("x-hwid", hwid)
                        setRequestProperty("x-device-os", "Android")
                        setRequestProperty("x-ver-os", Build.VERSION.RELEASE ?: "14")
                        setRequestProperty("x-device-model", Build.MODEL ?: "Android")
                    }
                }
                val code = conn.responseCode
                val limit = limitReached(conn)
                if (code !in 200..299) {
                    lastError = explain(code, null, limit, sub.sendHwid)
                    if (limit) break
                    continue
                }
                val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val userInfo = parseUserInfo(conn.getHeaderField("subscription-userinfo").orEmpty())
                val parsed = SubscriptionParser.parse(body, sub.id)
                if (parsed.servers.isNotEmpty()) {
                    return FetchResult(
                        ok = true,
                        servers = parsed.servers,
                        uploadBytes = userInfo.upload,
                        downloadBytes = userInfo.download,
                        totalBytes = userInfo.total,
                        expireEpochSec = userInfo.expire
                    )
                }
                lastError = explain(code, parsed, limit, sub.sendHwid)
                if (limit) break
            } catch (e: IOException) {
                // Another User-Agent does not open a closed road, it would only repeat the wait.
                lastError = "Сайт провайдера не открывается из этой сети. Подключитесь к Wi-Fi: серверы загрузятся сами, когда снова откроете приложение."
                break
            } catch (e: Exception) {
                lastError = "Ссылка записана с ошибкой. Скопируйте её у провайдера ещё раз."
            } finally {
                conn?.disconnect()
            }
        }
        return FetchResult(ok = false, error = lastError)
    }

    internal data class UserInfo(val upload: Long = 0, val download: Long = 0, val total: Long = 0, val expire: Long = 0)

    internal fun parseUserInfo(header: String): UserInfo {
        if (header.isBlank()) return UserInfo()
        val map = header.split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq).trim().lowercase() to (part.substring(eq + 1).trim().toLongOrNull() ?: 0L)
        }.toMap()
        return UserInfo(
            upload = map["upload"] ?: 0L,
            download = map["download"] ?: 0L,
            total = map["total"] ?: 0L,
            expire = map["expire"] ?: 0L
        )
    }
}
