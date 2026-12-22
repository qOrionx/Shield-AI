package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag

/**
 * Health of servers shared by every app on the current network. ScoreMatrix learns per app, so without this
 * each app had to discover on its own which of several hundred servers is alive.
 * Results are valid only for the network they were measured on: call [reset] when it changes.
 */
class ServerHealth(private val okTtlMs: Long = 15 * 60_000L, private val failTtlMs: Long = 5 * 60_000L) {
    private data class Mark(val ok: Boolean, val latencyMs: Long, val atMs: Long, val pingMs: Long = 0L)

    private val marks = HashMap<String, Mark>()

    @Volatile
    var version = 0L
        private set

    @Synchronized
    fun reset() {
        marks.clear()
        version++
    }

    @Synchronized
    fun ok(key: String, latencyMs: Long, pingMs: Long = 0L, nowMs: Long = System.currentTimeMillis()) {
        if (marks[key]?.ok != true) version++
        marks[key] = Mark(true, latencyMs, nowMs, pingMs)
    }

    @Synchronized
    fun fail(key: String, nowMs: Long = System.currentTimeMillis()) {
        if (marks[key]?.ok != false) version++
        marks[key] = Mark(false, 0, nowMs)
    }

    @Synchronized
    fun isLive(key: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        marks[key]?.let { it.ok && nowMs - it.atMs < okTtlMs } ?: false

    @Synchronized
    fun isDead(key: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        marks[key]?.let { !it.ok && nowMs - it.atMs < failTtlMs } ?: false

    @Synchronized
    fun latency(key: String, nowMs: Long = System.currentTimeMillis()): Long? =
        marks[key]?.takeIf { it.ok && nowMs - it.atMs < okTtlMs }?.latencyMs

    /** Phone to site and back on a ready connection: what is usually called ping. */
    @Synchronized
    fun ping(key: String): Long? = marks[key]?.takeIf { it.ok && it.pingMs > 0 }?.pingMs

    /** How long ago the server was confirmed; huge when never. */
    @Synchronized
    fun age(key: String, nowMs: Long = System.currentTimeMillis()): Long =
        marks[key]?.takeIf { it.ok }?.let { nowMs - it.atMs } ?: Long.MAX_VALUE

    /**
     * Spare servers for instant switching: a bridge first, because it survives when foreign addresses get blocked,
     * then the fastest others. All have different addresses: one blocked address must not take everything down.
     * When everything that works has the same address, another server of it is still better than none.
     */
    fun standby(servers: List<ServerEntry>, current: String, count: Int = 2, nowMs: Long = System.currentTimeMillis()): List<ServerEntry> {
        val used = hashSetOf(servers.firstOrNull { it.key == current }?.address.orEmpty())
        val live = live(servers, nowMs).filter { it.key != current }
        val bridge = live.firstOrNull { ServerTag.BRIDGE in it.tags && it.address !in used }
        return (listOfNotNull(bridge) + live).filter { used.add(it.address) }.ifEmpty { live }.take(count)
    }

    /** Live servers, best first: foreign exits before RU/BY ones, then by latency. */
    @Synchronized
    fun live(servers: List<ServerEntry>, nowMs: Long = System.currentTimeMillis()): List<ServerEntry> =
        servers.filter { it.supported && isLive(it.key, nowMs) }
            .sortedWith(compareBy({ isDomesticExit(it) }, { marks[it.key]?.latencyMs ?: Long.MAX_VALUE }))

    companion object {
        /** RU/BY exits open Google but not services that are blocked in or for these countries. */
        fun isDomesticExit(s: ServerEntry): Boolean =
            s.label.contains("\uD83C\uDDF7\uD83C\uDDFA") || s.label.contains("\uD83C\uDDE7\uD83C\uDDFE")

        private val operators = listOf(
            Regex("""мегафон|megafon"""), Regex("""(?<!\p{L})(мтс|mts)(?!\p{L})"""), Regex("""билайн|beeline"""),
            Regex("""теле\s?2|tele\s?2|(?<![\p{L}\d])[тt]2(?![\p{L}\d])"""), Regex("""йота|yota"""), Regex("""ростелеком|rostelecom""")
        )

        /** 0 - the label names the current mobile operator, 1 - names none, 2 - names only other ones. */
        fun operatorRank(label: String, operator: String): Int {
            if (operator.isBlank()) return 1
            val named = operators.filter { it.containsMatchIn(label.lowercase()) }
            return if (named.isEmpty()) 1 else if (named.any { it.containsMatchIn(operator.lowercase()) }) 0 else 2
        }

        /**
         * Order for checking many servers: likely candidates first, and different addresses before different
         * configurations of the same address, because a blocked address takes all its configurations down.
         * Subscriptions take turns, so that a small working one is not lost behind hundreds of dead servers.
         */
        fun checkOrder(
            servers: List<ServerEntry>, whitelist: Boolean, operator: String = "",
            expired: Set<String> = emptySet(), first: List<String> = emptyList(), isDead: (String) -> Boolean
        ): List<ServerEntry> {
            // 0 - made for this kind of network, 1 - bridges, 2 - the rest.
            fun tier(s: ServerEntry) = when {
                (ServerTag.WHITELIST in s.tags) == whitelist && ServerTag.BRIDGE !in s.tags -> 0
                ServerTag.BRIDGE in s.tags -> 1
                else -> 2
            }
            // 0 - worked here last time, 1 - ordinary, 2 - the subscription has ended, 3 - has just failed.
            fun group(s: ServerEntry) = when {
                isDead(s.key) -> 3
                s.key in first -> 0
                s.subscriptionId in expired -> 2
                else -> 1
            }
            val sameAddress = HashMap<String, Int>()
            val sameSource = HashMap<String, Int>()
            return servers.filter { it.supported }
                .sortedBy { isDomesticExit(it) }
                .map { s -> s to (sameAddress.merge(s.address, 1, Int::plus) ?: 1) }
                .sortedWith(compareBy({ group(it.first) }, { tier(it.first) }, { operatorRank(it.first.label, operator) }, { it.second }))
                .map { (s, _) -> s to (sameSource.merge("${group(s)}|${tier(s)}|${s.subscriptionId}", 1, Int::plus) ?: 1) }
                .sortedWith(compareBy({ group(it.first) }, { tier(it.first) }, { it.second }))
                .map { it.first }
        }
    }
}
