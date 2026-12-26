package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.SiteServers

class SiteServersTest {
    @Test fun `two failures in a row ask for a server, one does not`() {
        val s = SiteServers()
        assertFalse(s.note("www.example.com", false, 0))
        assertTrue(s.note("example.com", false, 5_000))
        assertFalse(s.note("example.com", false, 6_000) || s.note("example.com", false, 7_000), "the same site is not looked for again at once")
        assertFalse(s.note("example.com", false, 700_000))
        assertTrue(s.note("example.com", false, 701_000))
    }

    @Test fun `an answer or a long pause clears the count`() {
        val s = SiteServers()
        s.note("a.com", false, 0); s.note("a.com", true, 1_000)
        assertFalse(s.note("a.com", false, 2_000))
        assertFalse(s.note("a.com", false, 40_000))
        assertFalse(s.note("b.com", false, 41_000), "another site is counted apart")
    }

    @Test fun `only this site goes through its server and not for ever`() {
        val s = SiteServers()
        s.choose("www.a.com", "k2", 0)
        assertEquals("k2", s.serverFor("a.com", 1_000))
        assertNull(s.serverFor("b.com", 1_000))
        assertNull(s.serverFor("a.com", 7 * 3600_000L))
        s.choose("a.com", "k3", 0); s.clear()
        assertNull(s.serverFor("a.com", 1))
    }
}
