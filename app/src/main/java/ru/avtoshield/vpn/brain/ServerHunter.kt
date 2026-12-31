package ru.avtoshield.vpn.brain

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import ru.avtoshield.vpn.model.ServerEntry

/** [openMs] - a site opened from nothing, [pingMs] - a request and its answer on a ready connection. */
data class Timing(val openMs: Long, val pingMs: Long = 0L)

/**
 * Finds live servers among hundreds quickly: a cheap parallel TCP connect drops unreachable addresses, then
 * only the rest get a real request through the tunnel. An open port alone is not proof: during whitelists
 * some addresses accept a connection but pass no traffic.
 */
class ServerHunter(
    private val health: ServerHealth,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PROBE_BATCH),
    private val openPorts: suspend (Set<Pair<String, Int>>) -> Map<Pair<String, Int>, Long>,
    private val probe: (ServerEntry) -> Timing?
) {
    /**
     * Stops at [enough] live servers or after [limit] real checks. A network that blocks a kind of servers blocks all of
     * them, so a kind that has failed at several addresses in a row waits until everything else has been tried.
     */
    suspend fun hunt(
        servers: List<ServerEntry>, whitelist: Boolean, enough: Int = 5,
        operator: String = "", expired: Set<String> = emptySet(), first: List<String> = emptyList(), limit: Int = Int.MAX_VALUE,
        proven: Set<String> = emptySet(),
        stillValid: () -> Boolean = { true }, onFirst: (ServerEntry) -> Unit = {}
    ): Int = coroutineScope {
        var found = 0
        var asked = 0
        val failedAt = HashMap<String, HashSet<String>>()
        val later = ArrayList<ServerEntry>()
        /** False when there is no need to go on. */
        suspend fun check(list: List<ServerEntry>, last: Boolean): Boolean {
            val queue = ArrayDeque(list)
            while (queue.isNotEmpty() && asked < limit) {
                val group = ArrayList<ServerEntry>(PROBE_BATCH)
                while (group.size < PROBE_BATCH && queue.isNotEmpty()) {
                    val s = queue.removeFirst()
                    if (!last && (failedAt[s.kind]?.size ?: 0) >= HOPELESS) later += s else group += s
                }
                asked += group.size
                val results = group.map { s -> async(io) { s to probe(s) } }.awaitAll()
                if (!stillValid()) return false
                for ((s, ms) in results) if (ms == null) health.fail(s.key) else health.ok(s.key, ms.openMs, ms.pingMs, through = false)
                val good = results.filter { it.second != null }
                for ((s, _) in results - good.toSet()) failedAt.getOrPut(s.kind) { HashSet() } += s.address
                good.forEach { failedAt.remove(it.first.kind) }
                if (good.isNotEmpty() && found == 0) onFirst(health.live(good.map { it.first }).first())
                found += good.size
                if (found >= enough) return false
            }
            return asked < limit
        }
        val order = ServerHealth.checkOrder(servers, whitelist, operator, expired, first, proven) { health.isDead(it) }
        for (batch in order.chunked(TCP_BATCH)) {
            val open = openPorts(batch.filter { !it.udp }.mapTo(LinkedHashSet()) { it.address to it.port })
            if (!stillValid()) return@coroutineScope found
            val (reachable, closed) = batch.partition { it.udp || (it.address to it.port) in open }
            closed.forEach { health.fail(it.key, closed = true) }
            if (!check(reachable, last = false)) return@coroutineScope found
        }
        check(onePerAddress(later).take(LAST_CHANCE), last = true)
        found
    }

    /** Checks every server and leaves marks, [onDone] hears how many more are done. */
    suspend fun checkAll(servers: List<ServerEntry>, stillValid: () -> Boolean, atOnce: Int = ALL_BATCH, onDone: (Int) -> Unit) = coroutineScope {
        val pool = Dispatchers.IO.limitedParallelism(atOnce)
        for (batch in servers.filter { it.supported }.chunked(minOf(TCP_BATCH, atOnce * 2))) {
            val open = openPorts(batch.filter { !it.udp }.mapTo(LinkedHashSet()) { it.address to it.port })
            val (reachable, closed) = batch.partition { it.udp || (it.address to it.port) in open }
            if (!stillValid()) return@coroutineScope
            closed.forEach { health.fail(it.key, closed = true) }
            onDone(closed.size)
            reachable.map { s -> async(pool) {
                if (stillValid()) {
                    val t = probe(s)
                    if (stillValid()) {
                        if (t == null) health.fail(s.key) else health.ok(s.key, t.openMs, t.pingMs, through = false)
                        onDone(1)
                    }
                }
            } }.awaitAll()
        }
    }

    /** Servers that this network does not let to, checked through one that works. Failures leave the marks as they are. */
    suspend fun through(
        servers: List<ServerEntry>, enough: Int = Int.MAX_VALUE, stillValid: () -> Boolean, atOnce: Int = THROUGH_BATCH, onDone: (Int) -> Unit = {},
        ask: (ServerEntry) -> Timing?
    ): Int = coroutineScope {
        val pool = Dispatchers.IO.limitedParallelism(atOnce)
        var found = 0
        for (group in servers.chunked(if (enough == Int.MAX_VALUE) atOnce * 4 else PROBE_BATCH)) {
            val results = group.map { s -> async(pool) { (s to if (stillValid()) ask(s) else null).also { onDone(1) } } }.awaitAll()
            if (!stillValid()) break
            for ((s, t) in results) if (t != null) { health.ok(s.key, t.openMs, t.pingMs, through = true); found++ }
            if (found >= enough) break
        }
        found
    }

    private fun onePerAddress(servers: List<ServerEntry>): List<ServerEntry> {
        val turn = HashMap<String, Int>()
        return servers.map { it to (turn.merge(it.address, 1, Int::plus) ?: 1) }.sortedBy { it.second }.map { it.first }
    }

    /**
     * The hunt stops at the first few live servers, which are seldom the nearest. Here every server gets a cheap
     * connect, the nearest ones a real request, and the best of those another two, one at a time: requests made
     * together wait for each other on a mobile network.
     */
    suspend fun findFastest(servers: List<ServerEntry>, stillValid: () -> Boolean = { true }): ServerEntry? = coroutineScope {
        val times = HashMap<Pair<String, Int>, Long>()
        val usable = servers.filter { it.supported && !ServerHealth.isDomesticExit(it) }
        val (blind, seen) = usable.partition { it.udp }
        for (batch in seen.map { it.address to it.port }.distinct().chunked(TCP_BATCH)) {
            times += openPorts(batch.toSet())
            if (!stillValid()) return@coroutineScope null
        }
        val near = seen.filter { (it.address to it.port) in times }.sortedBy { times[it.address to it.port] }
            .groupBy { it.address }.values.flatMap { it.take(PER_ADDRESS) }
            .sortedBy { times[it.address to it.port] }.take(NEAREST)
        val known = health.live(servers).take(FINALISTS)
        val results = ArrayList<Pair<ServerEntry, Timing>>()
        // Servers over UDP cannot be sorted by a cheap connect: one of each address, until it is clear that they are cut off.
        val far = onePerAddress(blind.filter { !health.isDead(it.key) }).distinctBy { it.address }.take(BLIND)
        for (group in (near + known).distinctBy { it.key }.chunked(PROBE_BATCH / 2) + far.chunked(PROBE_BATCH / 2)) {
            if (group.first() in far && group.first() !== far.first() && results.none { it.first.udp }) break
            for ((s, t) in group.map { s -> async(io) { s to probe(s) } }.awaitAll())
                if (t == null) health.fail(s.key) else { health.ok(s.key, t.openMs, t.pingMs, through = false); results += s to t }
            if (!stillValid()) return@coroutineScope null
        }
        results.sortedBy { it.second.openMs }.take(FINALISTS).mapNotNull { (s, first) ->
            var best = first
            repeat(2) { probe(s)?.let { if (it.openMs < best.openMs) best = it } }
            if (!stillValid()) return@coroutineScope null
            health.ok(s.key, best.openMs, best.pingMs, through = false)
            s to best
        }.minByOrNull { it.second.openMs }?.first
    }

    companion object {
        private const val PER_ADDRESS = 2
        private const val NEAREST = 30
        private const val FINALISTS = 5
        private const val TCP_BATCH = 96
        private const val PROBE_BATCH = 10
        const val ALL_BATCH = 48
        const val THROUGH_BATCH = 24
        private const val HOPELESS = 5
        private const val LAST_CHANCE = 60
        private const val BLIND = 30
    }
}
