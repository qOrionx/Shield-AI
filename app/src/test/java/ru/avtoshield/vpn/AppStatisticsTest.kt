package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.AppStatistics
import ru.avtoshield.vpn.model.*
import ru.avtoshield.vpn.vpn.*

class AppStatisticsTest {
    @Test
    fun latePacketsOnlyUpdateCounters() {
        val stats = AppStatistics()
        stats.modify("a") { AppRuntimeState("a", currentRoute = RouteKind.VPN, currentServerKey = "new") }
        val snapshot = stats.states.value
        stats.applyBatch(listOf(
            TelemetryEvent("a", route = "VPN:new", latencyMs = 42, txBytes = 17),
            TelemetryEvent("a", route = "VPN:old", latencyMs = 350, outcome = "timeout", txBytes = 9),
            TelemetryEvent("a", route = "VPN:new", latencyMs = 12, outcome = "timeout", rxBytes = 45)
        ), setOf(2), 123)
        stats.mergeNew(snapshot)
        val app = stats.states.value.getValue("a")
        assertTrue(app.healthOk)
        assertEquals(42L, app.latencyMs)
        assertEquals(26L, app.txBytes)
        assertEquals(45L, app.rxBytes)
    }

    @Test
    fun oneFailureIsNotABadApplication() {
        val stats = AppStatistics()
        stats.modify("a") { AppRuntimeState("a", currentRoute = RouteKind.VPN, currentServerKey = "k") }
        fun after(vararg events: TelemetryEvent, at: Long = 1000): Boolean {
            stats.applyBatch(events.toList(), emptySet(), at)
            return stats.states.value.getValue("a").healthOk
        }
        val failure = TelemetryEvent("a", route = "VPN:k", outcome = "timeout")
        assertTrue(after(failure, failure), "two are not enough")
        assertTrue(after(failure.copy(outcome = "blackhole", proto = "udp")), "QUIC that does not pass is not a failure")
        assertTrue(after(failure, at = 100_000), "the old ones are forgotten")
        assertFalse(after(failure, failure, at = 100_500), "three in a row")
        assertFalse(after(TelemetryEvent("a", route = "VPN:k", outcome = "ok"), at = 100_600), "closed without an answer proves nothing")
        assertTrue(after(TelemetryEvent("a", route = "VPN:k", outcome = "open"), at = 100_700), "opened while the page is still open")
    }

    @Test
    fun monitorBacksOffAndRecoveryRemainsActive() {
        val times = (0..5).map { nextCheckMs(it) }
        assertEquals(listOf(30000L,90000L,180000L,300000L,300000L,300000L), times)
        val status = ConnectionState()
        status.set(VpnState.RECOVERING)
        assertTrue(status.running.value)
        status.set(VpnState.ERROR)
        assertFalse(status.running.value)
    }
}
