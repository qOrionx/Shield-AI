package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.WhitelistDetector
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode

class WhitelistDetectorTest {

    @Test
    fun `enters whitelist mode after hysteresis threshold and exits on recovery`() {
        val detector = WhitelistDetector(enterThreshold = 2, exitThreshold = 2)
        val wlSample = WhitelistDetector.MatrixSample(ruOkCount = 3, ruTotal = 4, globalOkCount = 0, globalTotal = 3)
        val okSample = WhitelistDetector.MatrixSample(ruOkCount = 3, ruTotal = 4, globalOkCount = 2, globalTotal = 3)

        // First WL sample does not flap immediately
        val r1 = detector.evaluate(wlSample)
        assertEquals(NetworkMode.NORMAL, r1.mode)
        assertFalse(r1.changed)

        // Second consecutive WL sample enters WHITELIST
        val r2 = detector.evaluate(wlSample)
        assertEquals(NetworkMode.WHITELIST, r2.mode)
        assertTrue(r2.changed)

        // Subsequent WL sample reports active WL cleanly instead of "3/2"
        val r3 = detector.evaluate(wlSample)
        assertEquals(NetworkMode.WHITELIST, r3.mode)
        assertFalse(r3.changed)
        assertTrue(r3.reason.contains("Белые списки включены"))

        // Offline sample keeps WHITELIST (no flapping)
        val off = detector.evaluate(WhitelistDetector.MatrixSample(0, 4, 0, 3))
        assertEquals(NetworkMode.WHITELIST, off.mode)
        assertFalse(off.changed)

        // Recovery requires 2 consecutive healthy global samples
        assertEquals(NetworkMode.WHITELIST, detector.evaluate(okSample).mode)
        val recovered = detector.evaluate(okSample)
        assertEquals(NetworkMode.NORMAL, recovered.mode)
        assertTrue(recovered.changed)
    }

    @Test
    fun `respects manual mode overrides`() {
        val detector = WhitelistDetector()
        val okSample = WhitelistDetector.MatrixSample(4, 4, 3, 3)
        assertEquals(NetworkMode.WHITELIST, detector.evaluate(okSample, ModeOverride.FORCE_WHITELIST).mode)
        val wlSample = WhitelistDetector.MatrixSample(4, 4, 0, 3)
        assertEquals(NetworkMode.NORMAL, detector.evaluate(wlSample, ModeOverride.FORCE_NORMAL).mode)
    }

    @Test
    fun `reports normal network cleanly without exit-from-whitelist text`() {
        val detector = WhitelistDetector()
        val r = detector.evaluate(WhitelistDetector.MatrixSample(4, 4, 3, 3))
        assertEquals(NetworkMode.NORMAL, r.mode)
        assertFalse(r.changed)
        assertTrue(r.reason.contains("обычная сеть"))
    }

    @Test
    fun `immediate mode skips hysteresis for manual check and network handoff`() {
        val detector = WhitelistDetector(enterThreshold = 2, exitThreshold = 2)
        val wlSample = WhitelistDetector.MatrixSample(4, 4, 0, 3)
        val okSample = WhitelistDetector.MatrixSample(4, 4, 3, 3)

        val entered = detector.evaluate(wlSample, ModeOverride.AUTO, immediate = true)
        assertEquals(NetworkMode.WHITELIST, entered.mode)
        assertTrue(entered.changed)

        val exited = detector.evaluate(okSample, ModeOverride.AUTO, immediate = true)
        assertEquals(NetworkMode.NORMAL, exited.mode)
        assertTrue(exited.changed)
    }
}
