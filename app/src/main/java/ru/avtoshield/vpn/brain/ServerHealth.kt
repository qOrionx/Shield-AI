package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag

/**
 * Health of servers shared by every app on the current network. ScoreMatrix learns per app, so without this
 * each app had to discover on its own which of several hundred servers is alive.
 * Results are valid only for the network they were measured on: call [reset] when it changes.
 */
class ServerHealth(private val okTtlMs: Long = 15 * 60_000L, private val failTtlMs: Long = 5 * 60_000L) {
    private data class Mark(val ok: Boolean, val latencyMs: Long, val atMs: Long, val pingMs: Long = 0L, val closed: Boolean = false, val through: Boolean = false)

    private val marks = HashMap<String, Mark>()

    @Volatile
    var version = 0L
        private set

    @Synchronized
    fun reset() {
        marks.clear()
        version++
    }

    /** [through] - this network does not let to the server, it answers through another one; null - the same way as before. */
    @Synchronized
    fun ok(key: String, latencyMs: Long, pingMs: Long = 0L, nowMs: Long = System.currentTimeMillis(), through: Boolean? = null) {
        val old = marks[key]
        if (old?.ok != true) version++
        marks[key] = Mark(true, latencyMs, nowMs, pingMs, through = through ?: (old?.through == true))
    }

    private data class Speed(val kbps: Int, val atMs: Long)
    private val speeds = HashMap<String, HashMap<String, Speed>>()

    /** Speeds belong to a network and are kept when it changes: measuring them again costs traffic. */
    @Volatile
    var network = ""

    private fun speeds(nowMs: Long) = speeds[network].orEmpty().filterValues { nowMs - it.atMs < SPEED_TTL_MS }

    /** [kbps] - how fast the server gave a download, 0 - it gave nothing. */
    @Synchronized
    fun measured(key: String, kbps: Int, nowMs: Long = System.currentTimeMillis()) {
        speeds.getOrPut(network) { HashMap() }[key] = Speed(kbps, nowMs)
        version++
    }

    @Synchronized
    fun speed(key: String, nowMs: Long = System.currentTimeMillis()): Int? = speeds(nowMs)[key]?.kbps

    /** From 0 to 1 beside the fastest known; 0 when it has not been measured. */
    @Synchronized
    fun quickness(key: String, nowMs: Long = System.currentTimeMillis()): Double {
        val known = speeds(nowMs)
        val best = known.values.maxOfOrNull { it.kbps } ?: return 0.0
        return if (best == 0) 0.0 else (known[key]?.kbps ?: 0).toDouble() / best
    }

    /**
     * Milliseconds until a page of a megabyte is here: the answer of the server and the download count together. One that
     * has not been measured is taken for no better than the slowest known.
     */
    @Synchronized
    fun cost(key: String, latencyMs: Long, nowMs: Long = System.currentTimeMillis()): Long = cost(key, latencyMs, speeds(nowMs))

    private fun cost(key: String, latencyMs: Long, known: Map<String, Speed>): Long {
        val kbps = known[key]?.kbps ?: known.values.filter { it.kbps > 0 }.minOfOrNull { it.kbps } ?: return latencyMs
        return latencyMs + 8_000_000L / kbps.coerceAtLeast(100)
    }

    /** The same for a live server, null for the others. */
    fun cost(key: String): Long? = latency(key)?.let { cost(key, it) }

    /** Another server has just worked through this one. */
    @Synchronized
    fun touch(key: String, nowMs: Long = System.currentTimeMillis()) {
        marks[key]?.takeIf { it.ok }?.let { marks[key] = it.copy(atMs = nowMs) }
    }

    /** [closed] - the address did not even accept a connection. */
    @Synchronized
    fun fail(key: String, nowMs: Long = System.currentTimeMillis(), closed: Boolean = false) {
        if (marks[key]?.ok != false) version++
        marks[key] = Mark(false, 0, nowMs, closed = closed)
    }

    /** [ms] is null when the server does not work, [closed] - even its port is closed, [through] - see [ok]. */
    data class Result(val ms: Long?, val closed: Boolean, val through: Boolean, val kbps: Int = 0)

    /** For the screen: the last result of every server in this network. */
    @Synchronized
    fun results(): Map<String, Result> {
        val known = speeds(System.currentTimeMillis())
        return marks.mapValues { (key, m) ->
            Result(if (m.ok) m.pingMs.takeIf { it > 0 } ?: m.latencyMs else null, m.closed, m.through, known[key]?.kbps ?: 0)
        }
    }

    @Synchronized
    fun isThrough(key: String): Boolean = marks[key]?.through ?: false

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
     * One of them goes another way, UDP next to TCP: a network that starts to cut one of the two leaves the other.
     */
    fun standby(servers: List<ServerEntry>, current: String, count: Int = 2, nowMs: Long = System.currentTimeMillis()): List<ServerEntry> {
        val now = servers.firstOrNull { it.key == current }
        val used = hashSetOf(now?.address.orEmpty())
        val works = live(servers, nowMs).filter { it.key != current }
        // Beside a server that keeps its connections - another such one, and one over TCP.
        if (now?.movable == true) {
            val same = works.firstOrNull { it.movable && it.address != now.address && !isDomesticExit(it) }
            val other = works.firstOrNull { !it.udp && !isThrough(it.key) && it.address != now.address }
            if (same != null && other != null) return listOf(same, other).take(count)
        }
        // Those behind another server go down together with it.
        val live = works.filter { !isThrough(it.key) }.ifEmpty { works }
        val bridge = live.firstOrNull { ServerTag.BRIDGE in it.tags && it.address !in used }
        val otherWay = live.firstOrNull { it.udp != (now?.udp ?: false) && it.address !in used && it.key != bridge?.key }
        return (listOfNotNull(bridge, otherWay) + live).filter { used.add(it.address) }.ifEmpty { live }.take(count)
    }

    /** Live servers, best first: foreign exits before RU/BY ones, those that open directly, then by [cost]. */
    @Synchronized
    fun live(servers: List<ServerEntry>, nowMs: Long = System.currentTimeMillis()): List<ServerEntry> {
        val known = speeds(nowMs)
        return servers.filter { it.supported && isLive(it.key, nowMs) }
            .sortedWith(compareBy({ isDomesticExit(it) }, { marks[it.key]?.through }, { s -> marks[s.key]?.let { cost(s.key, it.latencyMs, known) } ?: Long.MAX_VALUE }))
    }

    companion object {
        private const val SPEED_TTL_MS = 6 * 3600_000L

        fun speedWords(kbps: Int): String {
            val m = kbps / 1000.0
            return (if (m < 9.95) String.format(java.util.Locale.US, "%.1f", m).replace('.', ',') else Math.round(m).toString()) + " Мбит/с"
        }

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
         * Subscriptions and kinds of servers take turns, so that a small working group is not lost behind hundreds of
         * dead servers.
         */
        fun checkOrder(
            servers: List<ServerEntry>, whitelist: Boolean, operator: String = "",
            expired: Set<String> = emptySet(), first: List<String> = emptyList(), proven: Set<String> = emptySet(), isDead: (String) -> Boolean
        ): List<ServerEntry> {
            // 0 - made for this kind of network, 1 - bridges, 2 - the rest.
            fun tier(s: ServerEntry) = when {
                (ServerTag.WHITELIST in s.tags) == whitelist && ServerTag.BRIDGE !in s.tags -> 0
                ServerTag.BRIDGE in s.tags -> 1
                else -> 2
            }
            // Servers are checked at the same time as they are sorted: a mark that changes halfway breaks the sorting.
            val dead = servers.mapNotNullTo(HashSet()) { s -> s.key.takeIf(isDead) }
            // 0 - worked here last time, 1 - answered in the last full check, 2 - ordinary, 3 - the subscription has ended, 4 - has just failed.
            fun group(s: ServerEntry) = when {
                s.key in dead -> 4
                s.key in first -> 0
                s.subscriptionId in expired -> 3
                s.key in proven -> 1
                else -> 2
            }
            val sameAddress = HashMap<String, Int>()
            val sameSource = HashMap<String, Int>()
            return servers.filter { it.supported }
                .sortedBy { isDomesticExit(it) }
                .map { s -> s to (sameAddress.merge(s.address, 1, Int::plus) ?: 1) }
                .sortedWith(compareBy({ group(it.first) }, { tier(it.first) }, { operatorRank(it.first.label, operator) }, { it.second }))
                .map { (s, _) -> s to (sameSource.merge("${group(s)}|${tier(s)}|${s.subscriptionId}|${s.kind}", 1, Int::plus) ?: 1) }
                .sortedWith(compareBy({ group(it.first) }, { tier(it.first) }, { it.second }))
                .map { it.first }
        }
    }
}
