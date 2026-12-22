package ru.avtoshield.vpn.subscription

import ru.avtoshield.vpn.model.ServerEntry
import java.net.URI

internal fun isSubscriptionUrl(input: String): Boolean {
    val uri = try { URI(input.trim()) } catch (_: java.net.URISyntaxException) { return false }
    return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && (uri.port == -1 || uri.port in 1..65535)
}

// Keep each source's labels and tags on disk, but expose a single route per server.
internal class SubscriptionCatalog(initial: List<ServerEntry>) {
    var entries = initial
        private set
    val routes get() = entries.distinctBy { it.key }

    fun replace(id: String, servers: List<ServerEntry>) {
        entries = entries.filterNot { it.subscriptionId == id } + servers
    }
}

/**
 * Providers answer an ended or blocked subscription with a fake server whose name is the notice
 * ("Подписка закончилась"). It must not replace the real servers: they return to work after renewal.
 */
internal fun isNotice(s: ServerEntry): Boolean {
    val host = s.address.trim().lowercase()
    return host == "localhost" || host == "0.0.0.0" || host == "::1" || host == "::" || host.startsWith("127.") || s.port == 1
}

/**
 * The provider changes addresses and settings of its servers all the time. Pairs every server that has gone with
 * the one that came instead of it (same name), so that what the user has chosen follows the server.
 */
internal fun successors(old: List<ServerEntry>, new: List<ServerEntry>): Map<String, String> {
    val kept = new.mapTo(HashSet()) { it.key }
    val byLabel = new.groupBy { it.label.trim().lowercase() }
    val oldLabels = old.groupingBy { it.label.trim().lowercase() }.eachCount()
    return old.filter { it.key !in kept }.mapNotNull { o ->
        val name = o.label.trim().lowercase()
        val next = byLabel[name]?.singleOrNull()?.takeIf { oldLabels[name] == 1 } ?: return@mapNotNull null
        o.key to next.key
    }.toMap()
}
