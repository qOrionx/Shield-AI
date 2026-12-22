package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.ModemTuner

class ModemTunerTest {
    private val answer = "lock 7 0\n\n==\n1 1 -90 17 33 0 19.7 2118\n7 7 -87 21 49 0 41.7 3825\n"

    @Test
    fun `results of the search are read, the fastest first`() {
        val s = ModemTuner.parse(answer)
        assertEquals(listOf(7, 1), s.bands.map { it.number })
        assertEquals(7, s.locked)
        assertEquals(2600, s.bands[0].megahertz)
        assertEquals(49, s.bands[0].pingMs)
        assertEquals(0, ModemTuner.parse("auto\n\n==\n").locked)
        assertTrue(ModemTuner.parse("scan 20 8 28 5\n\n==\n").searching)
    }

    @Test
    fun `without the script nothing is offered and a failed search is told`() {
        val none = ModemTuner { 1 to "" }.apply { refresh() }
        assertFalse(none.state.value.available)
        val broken = ModemTuner { c -> if (c.contains(" scan")) 1 to "" else 0 to "auto\n\n==\n" }.apply { search() }
        assertTrue(broken.state.value.failed && broken.state.value.available && !broken.state.value.searching)
    }
}
