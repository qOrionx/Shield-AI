package ru.avtoshield.vpn.brain

import java.util.concurrent.ConcurrentHashMap

/**
 * Servers of single sites. A site may refuse the server that opens everything else, then it alone gets another one
 * and the rest of the browser stays where it was.
 */
class SiteServers(
    private val threshold: Int = 2,
    private val windowMs: Long = 30_000L,
    private val againMs: Long = 10 * 60_000L,
    private val keepMs: Long = 6 * 3600_000L
) {
    private class Chosen(val key: String, val untilMs: Long)

    private val chosen = ConcurrentHashMap<String, Chosen>()
    private val failures = HashMap<String, ArrayDeque<Long>>()
    private val asked = HashMap<String, Long>()

    private fun site(domain: String) = domain.lowercase().trimEnd('.').removePrefix("www.")

    fun serverFor(domain: String, nowMs: Long): String? {
        if (chosen.isEmpty()) return null
        val id = site(domain)
        val found = chosen[id] ?: return null
        if (nowMs >= found.untilMs) { chosen.remove(id); return null }
        return found.key
    }

    fun choose(domain: String, key: String, nowMs: Long) { chosen[site(domain)] = Chosen(key, nowMs + keepMs) }
    fun forget(domain: String) { chosen.remove(site(domain)) }

    /** True when the site has failed often enough to look for a server of its own. An answer clears the count. */
    @Synchronized
    fun note(domain: String, ok: Boolean, nowMs: Long): Boolean {
        val id = site(domain)
        if (id.isEmpty()) return false
        if (ok) { failures.remove(id); return false }
        if (nowMs - (asked[id] ?: Long.MIN_VALUE / 2) < againMs) return false
        val times = failures.getOrPut(id) { ArrayDeque() }
        times.addLast(nowMs)
        while (nowMs - times.first() > windowMs) times.removeFirst()
        if (times.size < threshold) return false
        failures.remove(id)
        asked[id] = nowMs
        if (asked.size > 500) asked.entries.removeAll { nowMs - it.value > againMs }
        return true
    }

    @Synchronized
    fun clear() { chosen.clear(); failures.clear(); asked.clear() }
}
