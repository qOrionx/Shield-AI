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
    suspend fun hunt(
        servers: List<ServerEntry>, whitelist: Boolean, enough: Int = 5,
        operator: String = "", expired: Set<String> = emptySet(), first: List<String> = emptyList(),
        stillValid: () -> Boolean = { true }, onFirst: (ServerEntry) -> Unit = {}
    ): Int = coroutineScope {
        var found = 0
        val order = ServerHealth.checkOrder(servers, whitelist, operator, expired, first) { health.isDead(it) }
        for (batch in order.chunked(TCP_BATCH)) {
            val open = openPorts(batch.mapTo(LinkedHashSet()) { it.address to it.port })
            if (!stillValid()) return@coroutineScope found
            val (reachable, closed) = batch.partition { (it.address to it.port) in open }
            closed.forEach { health.fail(it.key) }
            for (group in reachable.chunked(PROBE_BATCH)) {
                val results = group.map { s -> async(io) { s to probe(s) } }.awaitAll()
                if (!stillValid()) return@coroutineScope found
                for ((s, ms) in results) if (ms == null) health.fail(s.key) else health.ok(s.key, ms.openMs, ms.pingMs)
                val good = results.filter { it.second != null }
                if (good.isNotEmpty() && found == 0) onFirst(health.live(good.map { it.first }).first())
                found += good.size
                if (found >= enough) return@coroutineScope found
            }
        }
        found
    }

    /**
     * The hunt stops at the first few live servers, which are seldom the nearest. Here every server gets a cheap
     * connect, the nearest ones a real request, and the best of those another two, one at a time: requests made
     * together wait for each other on a mobile network.
     */
    suspend fun findFastest(servers: List<ServerEntry>, stillValid: () -> Boolean = { true }): ServerEntry? = coroutineScope {
        val times = HashMap<Pair<String, Int>, Long>()
        val usable = servers.filter { it.supported && !ServerHealth.isDomesticExit(it) }
        for (batch in usable.map { it.address to it.port }.distinct().chunked(TCP_BATCH)) {
            times += openPorts(batch.toSet())
            if (!stillValid()) return@coroutineScope null
        }
        val near = usable.filter { (it.address to it.port) in times }.sortedBy { times[it.address to it.port] }
            .groupBy { it.address }.values.flatMap { it.take(PER_ADDRESS) }
            .sortedBy { times[it.address to it.port] }.take(NEAREST)
        val known = health.live(servers).take(FINALISTS)
        val results = ArrayList<Pair<ServerEntry, Timing>>()
        for (group in (near + known).distinctBy { it.key }.chunked(PROBE_BATCH / 2)) {
            for ((s, t) in group.map { s -> async(io) { s to probe(s) } }.awaitAll())
                if (t == null) health.fail(s.key) else { health.ok(s.key, t.openMs, t.pingMs); results += s to t }
            if (!stillValid()) return@coroutineScope null
        }
        results.sortedBy { it.second.openMs }.take(FINALISTS).mapNotNull { (s, first) ->
            var best = first
            repeat(2) { probe(s)?.let { if (it.openMs < best.openMs) best = it } }
            if (!stillValid()) return@coroutineScope null
            health.ok(s.key, best.openMs, best.pingMs)
            s to best
        }.minByOrNull { it.second.openMs }?.first
    }

    companion object {
        private const val PER_ADDRESS = 2
        private const val NEAREST = 30
        private const val FINALISTS = 5
        private const val TCP_BATCH = 96
        private const val PROBE_BATCH = 10
    }
}
