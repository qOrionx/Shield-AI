package ru.avtoshield.vpn

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.ScoreMatrix
import ru.avtoshield.vpn.brain.ServerHealth
import ru.avtoshield.vpn.brain.ServerHunter
import ru.avtoshield.vpn.brain.Timing
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.ServerTag
import ru.avtoshield.vpn.subscription.SubscriptionParser
import java.util.Collections

class ServerHunterTest {
    private fun srv(key: String, label: String, host: String) =
        ServerEntry(key, label, "vless", outboundJson = "{}", subscriptionId = "s", address = host, port = 443,
            tags = SubscriptionParser.detectTags(label))

    @Test
    fun `whitelist servers are recognised by different provider labels`() {
        for (l in listOf("🇨🇭 ⭐️ LTE - Безлимитный #14 #2", "0.5X - LTE №2 - Швеция", "Обход белых списков", "Белые списки 3", "БС Москва", "WL-1", "LTE2"))
            assertTrue(ServerTag.WHITELIST in SubscriptionParser.detectTags(l), l)
        for (l in listOf("🇩🇪 Германия #3", "Filter", "Обходительный", "Эстония (Мост)"))
            assertFalse(ServerTag.WHITELIST in SubscriptionParser.detectTags(l), l)
    }

    @Test
    fun `finds the only live server among hundreds and probes only open addresses`() = runTest {
        val all = (1..500).map { srv("n$it", "Germany $it", "10.0.0.$it") } +
            (1..300).map { srv("l$it", "LTE $it", "10.1.${it % 60}.1") }
        val probed = Collections.synchronizedList(mutableListOf<String>())
        val health = ServerHealth()
        val hunter = ServerHunter(health, openPorts = { t -> t.filter { it.first == "10.1.7.1" || it.first == "10.1.8.1" }.associateWith { 50L } }) { s ->
            probed += s.key; if (s.address == "10.1.7.1") Timing(400) else null
        }
        assertTrue(hunter.hunt(all, whitelist = true) > 0)
        assertTrue(probed.size <= 10, "probed ${probed.size}")
        assertEquals("10.1.7.1", health.live(all).first().address)
    }

    @Test
    fun `a fast download beats an early answer and is remembered for its network`() {
        val all = listOf(srv("near", "Finland", "1"), srv("fast", "Sweden", "2"), srv("new", "Latvia", "3"))
        val health = ServerHealth()
        health.network = "home"
        health.ok("near", 200); health.ok("fast", 300); health.ok("new", 250)
        assertEquals(listOf("near", "new", "fast"), health.live(all).map { it.key })
        health.measured("near", 4_000); health.measured("fast", 40_000)
        assertEquals(listOf("fast", "near", "new"), health.live(all).map { it.key }, "an unknown one is no better than the slowest known")
        assertEquals("fast", ScoreMatrix(health = health).bestServer("any.app", all, whitelistMode = false)?.key)
        health.measured("fast", 0)
        assertEquals("fast", health.live(all).last().key, "gave nothing")
        health.network = "mobile"
        assertEquals("near", health.live(all).first().key, "another network has speeds of its own")
        health.network = "home"
        assertEquals(4_000, health.speed("near"))
        assertEquals("4,2 Мбит/с" to "24 Мбит/с", ServerHealth.speedWords(4_210) to ServerHealth.speedWords(23_600))
    }

    @Test
    fun `the fastest server is found wherever it stands and a near one behind a slow road is not chosen`() = runTest {
        val all = (1..400).map { srv("n$it", "Germany $it", "10.0.${it / 200}.${it % 200}") } + srv("ru", "🇷🇺 Москва", "10.9.9.9")
        val connect = all.associate { (it.address to it.port) to 100L + it.key.hashCode().mod(300) }.toMutableMap()
        connect["10.0.1.150" to 443] = 20L // n350: the entrance is near, the road behind it is long
        connect["10.0.1.190" to 443] = 40L // n390: the fastest
        connect["10.9.9.9" to 443] = 5L
        val tries = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val health = ServerHealth()
        val hunter = ServerHunter(health, openPorts = { t -> t.associateWith { connect.getValue(it) } }) { s ->
            tries.merge(s.key, 1, Int::plus)
            when (s.key) { "n350" -> Timing(1500, 400); "n390" -> Timing(210, 60); else -> Timing(600 + connect.getValue(s.address to s.port), 200) }
        }
        assertEquals("n390", hunter.findFastest(all)?.key)
        assertEquals("n390", health.live(all).first().key)
        assertEquals(60L, health.ping("n390"))
        assertTrue(tries.size <= 35 && !tries.containsKey("ru"), "probed ${tries.size}")
        assertEquals(3, tries["n390"])
    }

    @Test
    fun `every app uses a live server in whitelist mode even if it never tried it`() {
        val a = srv("dead", "LTE 1", "a"); val b = srv("live", "LTE 2", "b")
        val m = ScoreMatrix()
        repeat(5) { m.reward("app", "dead", whitelistVerified = true) }
        m.health.ok("live", 400)
        assertEquals("live", m.bestServer("app", listOf(a, b), whitelistMode = true)?.key)
        assertEquals("live", m.bestServer("new.app", listOf(a, b), whitelistMode = true)?.key)
    }

    @Test
    fun `foreign exits go before domestic ones and marks expire`() {
        val ru = srv("ru", "🇷🇺 LTE Москва", "a"); val ch = srv("ch", "🇨🇭 LTE", "b")
        val h = ServerHealth(okTtlMs = 1000)
        h.ok("ru", 50, nowMs = 0); h.ok("ch", 900, nowMs = 0)
        assertEquals(listOf("ch", "ru"), h.live(listOf(ru, ch), 500).map { it.key })
        assertTrue(h.live(listOf(ru, ch), 1000).isEmpty())
    }

    @Test
    fun `bridge is the first spare and spares never share an address`() {
        val cur = srv("cur", "🇨🇭 LTE 1", "a"); val same = srv("same", "🇳🇱 LTE 2", "a")
        val fast = srv("fast", "🇩🇪 LTE 3", "b"); val bridge = srv("bridge", "🇪🇪 Эстония (Мост)", "c")
        assertTrue(ServerTag.BRIDGE in bridge.tags && ServerTag.BRIDGE !in srv("x", "Мостар", "z").tags)
        val h = ServerHealth()
        h.ok("cur", 300); h.ok("same", 100); h.ok("fast", 200); h.ok("bridge", 900)
        assertEquals(listOf("bridge", "fast"), h.standby(listOf(cur, same, fast, bridge), "cur").map { it.key })
        h.fail("bridge")
        assertEquals(listOf("fast"), h.standby(listOf(cur, same, fast, bridge), "cur").map { it.key })
        // Only one address works: its other server is the spare, otherwise the search would never end.
        assertEquals(listOf("same"), h.standby(listOf(cur, same), "cur").map { it.key })
    }

    @Test
    fun `whitelist servers are checked first, bridges second`() {
        val all = listOf(srv("de", "Германия", "a"), srv("br", "Мост 1", "b"), srv("l1", "LTE 1", "c"), srv("l2", "LTE 2", "c"), srv("l3", "LTE 3", "d"))
        assertEquals(listOf("l1", "l3", "l2", "br", "de"), ServerHealth.checkOrder(all, true) { false }.map { it.key })
        assertEquals("de", ServerHealth.checkOrder(all, false) { false }.first().key)
    }

    @Test
    fun `faster live server wins`() {
        val a = srv("slow", "LTE 1", "a"); val b = srv("fast", "LTE 2", "b")
        val m = ScoreMatrix()
        m.health.ok("slow", 1400); m.health.ok("fast", 300)
        assertEquals("fast", m.bestServer("app", listOf(a, b), whitelistMode = true)?.key)
    }

    @Test
    fun `small second subscription is checked at once and the operator's own server goes first`() {
        val big = (1..800).map { srv("b$it", "LTE №$it", "10.0.${it / 200}.${it % 200}") }
        val small = (1..14).map { srv("s$it", "LTE $it", "10.9.0.$it").copy(subscriptionId = "steel") } +
            srv("mts", "LTE МТС", "10.9.1.1").copy(subscriptionId = "steel") +
            srv("mega", "LTE 5 МегаФон", "10.9.1.2").copy(subscriptionId = "steel")
        val order = ServerHealth.checkOrder(big + small, true, operator = "MegaFon RUS") { false }.map { it.key }
        assertTrue(order.indexOf("mega") < 2, "mega at ${order.indexOf("mega")}")
        assertTrue(order.indexOf("mts") > order.indexOf("s14"))
        assertTrue(order.indexOf("s14") < 40)
    }

    @Test
    fun `ended subscription is the last resort and comes back after renewal`() {
        val old = srv("old", "LTE 1", "a").copy(subscriptionId = "month"); val ok = srv("ok", "Германия", "b").copy(subscriptionId = "steel")
        assertEquals(listOf("ok", "old"), ServerHealth.checkOrder(listOf(old, ok), true, expired = setOf("month")) { false }.map { it.key })
        assertEquals(listOf("old", "ok"), ServerHealth.checkOrder(listOf(old, ok), true) { false }.map { it.key })
        val sub = ru.avtoshield.vpn.model.SubscriptionConfig("month", "m", "", expireEpochSec = 1000)
        assertTrue(sub.ended(1_001_000)); assertFalse(sub.ended(999_000)); assertFalse(sub.copy(expireEpochSec = 9_000).ended(1_001_000))
        assertTrue(sub.copy(expireEpochSec = 0, totalBytes = 10, downloadBytes = 10).ended(0))
    }

    @Test
    fun `servers that worked last time are checked first`() {
        val all = (1..50).map { srv("s$it", "LTE $it", "10.0.0.$it") }
        assertEquals("s42", ServerHealth.checkOrder(all, true, first = listOf("s42")) { false }.first().key)
        // Those that answered in the last full check go right after the ones used last.
        assertEquals(listOf("s42", "s37"), ServerHealth.checkOrder(all, true, first = listOf("s42"), proven = setOf("s37")) { false }.take(2).map { it.key })
    }

    @Test
    fun `notice instead of servers is recognised and a replaced server is followed by its name`() {
        assertTrue(ru.avtoshield.vpn.subscription.isNotice(srv("n", "Подписка закончилась", "0.0.0.0")))
        assertTrue(ru.avtoshield.vpn.subscription.isNotice(srv("n", "Оплатите", "127.0.0.1")))
        assertFalse(ru.avtoshield.vpn.subscription.isNotice(srv("n", "Германия", "10.1.2.3")))
        val old = listOf(srv("a", "Германия", "1"), srv("b", "LTE", "2"), srv("c", "LTE", "3"), srv("d", "Мост", "4"))
        val new = listOf(srv("a2", "Германия", "9"), srv("b2", "LTE", "8"), srv("d", "Мост", "4"))
        // "LTE" was two servers, so it is unknown which one came instead; "Мост" has not changed.
        assertEquals(mapOf("a" to "a2"), ru.avtoshield.vpn.subscription.successors(old, new))
    }

    @Test
    fun `StealthSurf names are understood`() {
        for (name in listOf("LTE ❶ | Все операторы", "⚡ LTE 5 | МЕГАФОН", "Белый интернет #8 | Все операторы"))
            assertTrue(ru.avtoshield.vpn.model.ServerTag.WHITELIST in SubscriptionParser.detectTags(name), name)
        assertFalse(ru.avtoshield.vpn.model.ServerTag.WHITELIST in SubscriptionParser.detectTags("WIFI | НЕ МОБИЛЬНЫЙ!"))
        assertEquals(0, ServerHealth.operatorRank("⚡ LTE 5 | МЕГАФОН", "MegaFon RUS"))
        assertEquals(1, ServerHealth.operatorRank("LTE ❶ | Все операторы", "MegaFon RUS"))
        assertEquals(2, ServerHealth.operatorRank("LTE ❹ | Билайн, Теле2, МТС", "MegaFon RUS"))
    }

    private fun udp(key: String, host: String) = srv(key, "LTE $key", host).copy(kind = "hysteria2", udp = true)

    @Test
    fun `servers over UDP have no port to knock on and are asked at once`() = runTest {
        val all = listOf(udp("hy", "10.2.0.1")) + (1..50).map { srv("n$it", "LTE $it", "10.3.0.$it") }
        val knocked = Collections.synchronizedList(mutableListOf<String>())
        val health = ServerHealth()
        val hunter = ServerHunter(health, openPorts = { t -> knocked += t.map { it.first }; emptyMap() }) { if (it.udp) Timing(300) else null }
        assertEquals(1, hunter.hunt(all, whitelist = true))
        assertTrue(health.isLive("hy") && "10.2.0.1" !in knocked)
        assertTrue(health.results().getValue("n1").closed && !health.results().getValue("hy").closed)
    }

    @Test
    fun `a blocked kind of servers does not hold up the others`() = runTest {
        val blocked = (1..300).map { udp("hy$it", "10.2.${it / 100}.${it % 100}") }
        val works = (1..3).map { srv("tls$it", "Germany $it", "10.4.0.$it").copy(kind = "vless/ws/tls") }
        val probed = Collections.synchronizedList(mutableListOf<String>())
        val hunter = ServerHunter(ServerHealth(), openPorts = { t -> t.associateWith { 50L } }) { s ->
            probed += s.key; if (s.udp) null else Timing(400)
        }
        assertEquals(3, hunter.hunt(blocked + works, whitelist = true, enough = 3))
        assertTrue(probed.size < 30, "probed ${probed.size}")
    }

    @Test
    fun `when only the blocked kind is left it still gets a chance`() = runTest {
        val all = (1..60).map { udp("hy$it", "10.2.0.$it") }
        val hunter = ServerHunter(ServerHealth(), openPorts = { emptyMap() }) { s -> if (s.key == "hy40") Timing(500) else null }
        assertEquals(1, hunter.hunt(all, whitelist = true))
    }

    @Test
    fun `a spare goes the other way`() {
        val h = ServerHealth()
        val all = listOf(srv("cur", "🇩🇪 1", "a"), srv("tcp1", "🇩🇪 2", "b"), srv("tcp2", "🇩🇪 3", "c"), udp("hy", "d"))
        h.ok("cur", 100); h.ok("tcp1", 110); h.ok("tcp2", 120); h.ok("hy", 900)
        assertEquals(listOf("hy", "tcp1"), h.standby(all, "cur").map { it.key })
    }

    @Test
    fun `servers behind another one are marked, come last and are not spares`() = runTest {
        val near = srv("near", "🇩🇪 LTE", "a"); val far = srv("far", "🇫🇷 Франция", "b"); val dead = srv("dead", "🇫🇷 2", "c")
        val h = ServerHealth()
        val hunter = ServerHunter(h, openPorts = { emptyMap() }) { null }
        h.ok("near", 900)
        val done = java.util.concurrent.atomic.AtomicInteger()
        assertEquals(1, hunter.through(listOf(far, dead), stillValid = { true }, onDone = { done.addAndGet(it) }) { if (it.key == "far") Timing(300) else null })
        assertEquals(2, done.get())
        assertTrue(h.isThrough("far") && !h.isThrough("near"))
        assertEquals(listOf("near", "far"), h.live(listOf(far, dead, near)).map { it.key })
        assertEquals("near", ScoreMatrix(health = h).bestServer("app", listOf(far, near), whitelistMode = false)?.key)
        h.ok("far", 200) // an ordinary repeated check goes the same way
        assertTrue(h.isThrough("far"))
        h.ok("other", 500)
        assertEquals(listOf("other"), h.standby(listOf(near, far, srv("other", "🇳🇱 3", "d")), "near").map { it.key })
    }

    @Test
    fun `only a Russian exit is open, so a foreign one behind it is better`() {
        val ru = srv("ru", "🇷🇺 LTE", "a"); val far = srv("far", "🇫🇷 Франция", "b")
        val h = ServerHealth(); h.ok("ru", 100); h.ok("far", 700, through = true)
        assertEquals("far", h.live(listOf(ru, far)).first().key)
        assertEquals("far", ScoreMatrix(health = h).bestServer("app", listOf(ru, far), whitelistMode = true)?.key)
    }

    @Test
    fun `the server chosen by the user is used while it works`() {
        val a = srv("fast", "🇩🇪 1", "a"); val b = srv("mine", "🇫🇷 2", "b")
        val h = ServerHealth(); val m = ScoreMatrix(health = h)
        m.chosen = "mine"
        h.ok("fast", 100); h.ok("mine", 900, through = true)
        assertEquals("mine", m.bestServer("app", listOf(a, b), whitelistMode = false)?.key)
        h.fail("mine")
        assertEquals("fast", m.bestServer("app", listOf(a, b), whitelistMode = false)?.key)
    }

    @Test
    fun `the full check asks everyone`() = runTest {
        val all = (1..150).map { srv("n$it", "S $it", "10.5.0.$it") } + (1..50).map { udp("hy$it", "10.6.0.$it") }
        val h = ServerHealth(); val done = java.util.concurrent.atomic.AtomicInteger()
        val hunter = ServerHunter(h, openPorts = { t -> t.filter { it.first.endsWith("7") }.associateWith { 20L } }) { Timing(100) }
        hunter.checkAll(all, { true }) { done.addAndGet(it) }
        assertEquals(200, done.get())
        assertEquals(200, h.results().size)
        assertEquals(50 + 15, h.live(all).size)
    }
}
