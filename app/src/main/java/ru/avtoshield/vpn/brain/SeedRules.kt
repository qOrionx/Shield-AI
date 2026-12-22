package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.RouteKind

/**
 * Initial smart heuristics before empirical scores are learned.
 * These are starting hints only — the Brain still probes and adapts automatically.
 */
object SeedRules {

    enum class AppProfile {
        RU_DIRECT,       // Try DIRECT first even on normal/whitelist networks (VK, MAX, banks, Gosuslugi)
        DPI_PREFERRED,   // Try DPI_BYPASS first in NORMAL mode, fall back to VPN (YouTube, Discord)
        GEO_SENSITIVE,   // Prefer VPN servers verified free of geo-blocks (Gemini, AI apps)
        GENERAL          // Ladder: try DIRECT -> DPI_BYPASS -> VPN
    }

    data class ServiceProbeSpec(
        val url: String,
        val readBody: Boolean = false,
        val checkGeoBlock: Boolean = false
    )

    private val ruPackages = setOf(
        "com.vkontakte.android",
        "com.vk.im",
        "com.vk.vkvideo",
        "ru.oneme.app",            // MAX
        "ru.vk.max",               // MAX alt package
        "ru.rostel",               // Gosuslugi
        "ru.rostel.gosuslugi",
        "ru.gosuslugi.pos",
        "ru.gosuslugi.auto",
        "ru.gosuslugi.culture",
        "ru.sberbankmobile",
        "com.idamob.tinkoff.android",
        "ru.vtb24.mobilebanking.android",
        "ru.alfabank.mobile.android",
        "ru.yandex.searchplugin",
        "ru.yandex.yandexmaps",
        "ru.yandex.taxi",
        "ru.yandex.music",
        "ru.yandex.mail",
        "ru.yandex.disk",
        "ru.yandex.metro",
        "ru.yandex.telemost",
        "ru.yandex.translate",
        "ru.yandex.weatherplugin",
        "ru.ozon.app.android",
        "com.wildberries.ru",
        "ru.mail.mailapp",
        "ru.mts.mymts",
        "ru.beeline.services",
        "ru.megafon.mlk",
        "ru.tele2.mytele2",
        "ru.avito",
        "ru.kinopoisk",
        "ru.dublgis.dgismobile"
    )

    private val vendorBackgroundPackages = setOf(
        "com.vivo.pushservice",
        "com.baidu.map.location",
        "com.amap.android.location",
        "com.bbk.iqoo.logsystem",
        "com.mobiletools.systemhelper"
    )

    private val dpiPackages = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "app.revanced.android.gms",
        "com.discord",
        "com.google.android.apps.youtube.music"
    )

    private val browserPackages = setOf(
        "org.mozilla.firefox",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.vivaldi.browser",
        "org.cromite.cromite",
        "com.yandex.browser"
    )

    private val geoSensitivePackages = setOf(
        "com.google.android.apps.bard",     // Gemini
        "com.google.android.apps.labs.language.tailwind", // NotebookLM
        "com.openai.chatgpt",
        "com.openai.sora",
        "com.anthropic.claude",
        "ai.perplexity.app.android",
        "com.google.android.apps.ai.wallpapers",
        "com.spotify.music",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.instagram.android",
        "com.facebook.katana",
        "com.twitter.android",
        "xyz.blueskyweb.app"
    )

    private val ruDomainSuffixes = listOf(
        ".ru", ".su", ".rf", ".xn--p1ai", ".moscow", ".spb.ru",
        "vk.com", "vk.me", "vkvideo.ru", "userapi.com", "vk-portal.net",
        "yandex.net", "yandex.com", "ya.ru", "yastatic.net", "mail.ru",
        "max.ru", "oneme.ru", "gosuslugi.ru", "sberbank.ru", "tbank.ru",
        "ozon.ru", "wildberries.ru"
    )

    private val dpiDomains = listOf(
        "youtube.com", "googlevideo.com", "ytimg.com", "youtu.be",
        "youtubei.googleapis.com", "discord.com", "discordapp.com",
        "discordapp.net", "discord.media"
    )

    private val geminiDomains = listOf(
        "gemini.google.com", "generativelanguage.googleapis.com",
        "bard.google.com", "daily-cloudcode-pa.googleapis.com", "aistudio.google.com",
        // Google app (com.google.android.googlequicksearchbox) sends Gemini chat requests here:
        "robinfrontend-pa.googleapis.com", "proactivebackend-pa.googleapis.com",
        "alkalimakersuite-pa.googleapis.com", "assistant-s3-pa.googleapis.com",
        "gemini.googleapis.com", "aiplatform.googleapis.com",
        "notebooklm.google.com", "geller-pa.googleapis.com"
    )

    private val geoSensitiveDomains = listOf(
        "chatgpt.com", "openai.com", "oaistatic.com", "oaiusercontent.com",
        "sora.com", "claude.ai", "anthropic.com", "perplexity.ai",
        "spotify.com", "scdn.co", "grok.com", "x.ai", "copilot.microsoft.com",
        "character.ai", "poe.com", "midjourney.com", "cursor.com", "cursor.sh"
    )

    private val blockedDomains = listOf(
        "instagram.com", "cdninstagram.com",
        "facebook.com", "fbcdn.net", "facebook.net", "c10r.facebook.com",
        "twitter.com", "x.com", "twimg.com", "t.co",
        "rutracker.org", "rutracker.cc", "ntc.party",
        "apkmirror.com", "telegram.org", "t.me", "telegram.me",
        "whatsapp.com", "whatsapp.net", "proton.me", "protonmail.com",
        "patreon.com", "medium.com", "linkedin.com", "bbc.com", "dw.com",
        "meduza.io", "notion.so", "figma.com"
    )

    fun classifyPackage(pkg: String): AppProfile {
        val p = pkg.lowercase()
        return when {
            p in ruPackages || p.startsWith("ru.gosuslugi") || p.startsWith("ru.sberbank") ||
                p.startsWith("ru.gazprombank") || p.startsWith("ru.dublgis") ||
                p.startsWith("ru.yandex.") || (p.startsWith("com.yandex.") && p != "com.yandex.browser") ||
                p.startsWith("com.vk.") || isRussianName(p) -> AppProfile.RU_DIRECT
            p in dpiPackages -> AppProfile.DPI_PREFERRED
            p in geoSensitivePackages || p.contains("gemini") || p.contains("bard") -> AppProfile.GEO_SENSITIVE
            else -> AppProfile.GENERAL
        }
    }

    /** Names of Russian banks, shops, operators and state services: there are far more of them than any list holds. */
    private val ruBrands = setOf(
        "sberbank", "tinkoff", "tbank", "alfabank", "vtb", "raiffeisen", "gazprombank", "sovcombank", "otkritie",
        "rosbank", "pochtabank", "psbank", "homecredit", "mtsbank", "ozon", "wildberries", "avito", "gosuslugi", "nalog",
        "megafon", "rostelecom", "beeline", "tele2", "yota", "yandex", "kinopoisk", "rutube", "dublgis",
        "magnit", "pyaterochka", "perekrestok", "samokat", "lenta", "mvideo", "dnsshop", "citilink", "sbermarket",
        "rzd", "aeroflot", "russianpost", "mosmetro", "mirpay", "cian", "domclick", "drom", "autoru"
    )

    private fun isRussianName(p: String): Boolean =
        !p.startsWith("ru.avtoshield") && p !in browserPackages &&
            (p.startsWith("ru.") || p.endsWith(".ru") || p.split('.').any { it in ruBrands })

    fun isBrowserPackage(pkg: String): Boolean = pkg.lowercase() in browserPackages

    fun isVendorBackgroundPackage(pkg: String): Boolean = pkg.lowercase() in vendorBackgroundPackages

    fun isRussianDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        if (d.isEmpty()) return false
        return ruDomainSuffixes.any { suffix ->
            if (suffix.startsWith(".")) d.endsWith(suffix)
            else d == suffix || d.endsWith(".$suffix")
        }
    }

    fun isDpiDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        return dpiDomains.any { d == it || d.endsWith(".$it") }
    }

    fun isGeminiDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        return geminiDomains.any { d == it || d.endsWith(".$it") }
    }

    fun isGeoSensitiveDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        return geoSensitiveDomains.any { d == it || d.endsWith(".$it") }
    }

    fun isBlockedDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        return blockedDomains.any { d == it || d.endsWith(".$it") }
    }

    fun extractBaseDomain(domain: String): String {
        val d = domain.lowercase().trimEnd('.')
        if (d.isBlank() || !d.contains('.') || isIpv4Address(d)) return ""
        val parts = d.split('.').filter { it.isNotBlank() }
        if (parts.size < 2) return d
        return parts.takeLast(2).joinToString(".")
    }

    fun isVideoCdnDomain(domain: String): Boolean {
        val d = domain.lowercase().trimEnd('.')
        return d == "googlevideo.com" || d.endsWith(".googlevideo.com")
    }

    fun isLanOrTailscaleIp(ip: String): Boolean {
        if (ip.isBlank()) return false
        val low = ip.lowercase()
        return low.startsWith("10.") ||
            low.startsWith("192.168.") ||
            low.startsWith("127.") ||
            low.startsWith("169.254.") ||
            low == "::1" ||
            low.startsWith("fe80:") ||
            low.startsWith("fd7a:115c:a1e0:") ||
            isInCidrPrefix172(low) ||
            isInTailscaleCgnat(low)
    }

    private fun isInCidrPrefix172(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4 || parts[0] != "172") return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 16..31
    }

    private fun isInTailscaleCgnat(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4 || parts[0] != "100") return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 64..127
    }

    fun defaultProbesForPackage(pkg: String, recentDomains: List<String> = emptyList()): List<ServiceProbeSpec> {
        val p = pkg.lowercase()
        when {
            p == "com.google.android.apps.bard" || p.contains("gemini") -> return listOf(
                ServiceProbeSpec("https://gemini.google.com/app", readBody = true, checkGeoBlock = true),
                ServiceProbeSpec("https://daily-cloudcode-pa.googleapis.com/", readBody = true, checkGeoBlock = true)
            )
            p.contains("youtube") || p == "app.revanced.android.gms" -> return listOf(
                ServiceProbeSpec("https://www.youtube.com/generate_204", readBody = false),
                ServiceProbeSpec("https://i.ytimg.com/generate_204", readBody = false)
            )
            p == "com.discord" -> return listOf(
                ServiceProbeSpec("https://discord.com/api/v9/gateway", readBody = false)
            )
            p.startsWith("com.vk") -> return listOf(
                ServiceProbeSpec("https://vk.com/", readBody = false)
            )
            p == "ru.oneme.app" || p == "ru.vk.max" -> return listOf(
                ServiceProbeSpec("https://max.ru/", readBody = false)
            )
            p == "com.openai.chatgpt" -> return listOf(
                ServiceProbeSpec("https://chatgpt.com/", readBody = true, checkGeoBlock = true)
            )
            p == "com.openai.sora" -> return listOf(
                ServiceProbeSpec("https://sora.com/", readBody = true, checkGeoBlock = true)
            )
            p == "com.anthropic.claude" -> return listOf(
                ServiceProbeSpec("https://claude.ai/", readBody = true, checkGeoBlock = true)
            )
            p == "ai.perplexity.app.android" -> return listOf(
                ServiceProbeSpec("https://www.perplexity.ai/", readBody = true, checkGeoBlock = true)
            )
            p == "com.spotify.music" -> return listOf(
                ServiceProbeSpec("https://open.spotify.com/", readBody = true, checkGeoBlock = true)
            )
            p in browserPackages -> return listOf(
                ServiceProbeSpec("https://connectivitycheck.gstatic.com/generate_204", readBody = false)
            )
        }
        val dynamic = recentDomains
            .filter { d ->
                val low = d.lowercase()
                low.contains('.') &&
                    !isIpv4Address(low) &&
                    !low.contains("telemetry") &&
                    !low.contains("analytics") &&
                    !low.contains("metrics") &&
                    !low.contains("crashlytics") &&
                    !low.contains("sentry")
            }
            .distinct()
            .take(2)
            .map { ServiceProbeSpec("https://$it/", readBody = false) }
        return dynamic.ifEmpty {
            listOf(ServiceProbeSpec("https://connectivitycheck.gstatic.com/generate_204", readBody = false))
        }
    }

    private fun isIpv4Address(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    fun initialRouteHint(pkg: String): RouteKind {
        return when (classifyPackage(pkg)) {
            AppProfile.RU_DIRECT -> RouteKind.DIRECT
            AppProfile.DPI_PREFERRED -> RouteKind.DPI_BYPASS
            AppProfile.GEO_SENSITIVE -> RouteKind.VPN
            AppProfile.GENERAL -> RouteKind.DIRECT
        }
    }
}
