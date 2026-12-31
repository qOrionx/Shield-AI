package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.vpn.TunnelWatch

class TunnelWatchTest {
    private val watch = TunnelWatch()
    private var now = 1_000_000L
    private var out = 1_000L
    private var back = 1_000L
    private var tx = 1_000L
    private var rx = 1_000L

    /** Seconds until the watch asks for a restart, null when it does not. Numbers are added at every look. */
    private fun wait(seconds: Int, out: Int = 0, back: Int = 0, tx: Int = 0, rx: Int = 0): Int? {
        for (i in 1..seconds / 15) {
            now += TunnelWatch.LOOK_MS
            this.out += out; this.back += back; this.tx += tx; this.rx += rx
            if (watch.look(now, this.out, this.back, this.tx, this.rx)) return i * 15
        }
        return null
    }

    @Test
    fun `a phone nobody uses is left alone`() = assertNull(wait(4 * 3600))

    @Test
    fun `a tunnel that takes packets and gives nothing back is started again`() {
        assertNull(wait(60, out = 20, back = 20, tx = 1500, rx = 5000))
        assertEquals(45, wait(300, out = 6))
    }

    @Test
    fun `a core that hears nothing from outside is started again`() {
        assertNull(wait(60, out = 20, back = 20, tx = 1500, rx = 5000))
        assertEquals(45, wait(300, out = 20, back = 20, tx = 1500))
    }

    @Test
    fun `answers however rare and lonely packets are no trouble`() {
        repeat(20) {
            assertNull(wait(30, out = 20, tx = 1500))
            assertNull(wait(15, out = 20, back = 1, tx = 1500, rx = 60))
        }
        assertNull(wait(300, tx = 130), "somebody looks for a TV")
        assertNull(wait(45, out = 1), "a few packets without an answer")
        watch.forget()
        assertNull(wait(15, out = 500))
        assertNull(wait(600), "one burst and then nobody asks")
    }

    @Test
    fun `restarts that do not help become rare`() {
        val pauses = (1..5).map { wait(7200, out = 20).also { watch.restarted(now) } }
        assertEquals(listOf(60, 180, 600, 1800, 1800), pauses)
    }

    @Test
    fun `the time with the screen off does not count`() {
        assertNull(wait(45, out = 20))
        now += 3_600_000
        watch.forget()
        assertEquals(60, wait(300, out = 20))
    }

    @Test
    fun `counters that cannot be read say nothing`() {
        repeat(20) { now += TunnelWatch.LOOK_MS; assertEquals(false, watch.look(now, -1, -1, 5, 5)) }
    }
}
