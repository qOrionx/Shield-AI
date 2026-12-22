package ru.avtoshield.vpn.brain

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import ru.avtoshield.vpn.model.ServerEntry

/**
 * Finds live servers among hundreds quickly: a cheap parallel TCP connect drops unreachable addresses, then
 * only the rest get a real request through the tunnel. An open port alone is not proof: during whitelists
 * some addresses accept a connection but pass no traffic.
 */
class ServerHunter(
    private val health: ServerHealth,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PROBE_BATCH),
    private val openPorts: suspend (Set<Pair<String, Int>>) -> Set<Pair<String, Int>>,
    private val probe: (ServerEntry) -> Long?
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
                for ((s, ms) in results) if (ms == null) health.fail(s.key) else health.ok(s.key, ms)
                val good = results.filter { it.second != null }
                if (good.isNotEmpty() && found == 0) onFirst(health.live(good.map { it.first }).first())
                found += good.size
                if (found >= enough) return@coroutineScope found
            }
        }
        found
    }

    companion object {
        private const val TCP_BATCH = 96
        private const val PROBE_BATCH = 10
    }
}
