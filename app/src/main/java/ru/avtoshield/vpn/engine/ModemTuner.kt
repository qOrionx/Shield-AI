package ru.avtoshield.vpn.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A phone stays on the loudest LTE band even when a quieter one is several times faster. The script of the Pova module
 * tries every band the modem has, measures it and keeps the best; without root and that script nothing is shown.
 */
class ModemTuner(private val run: (String) -> Pair<Int, String> = ::runRoot) {
    data class Band(val number: Int, val signal: Int, val pingMs: Int, val mbps: Double) {
        /** What people see in the operator's coverage maps. */
        val megahertz: Int? get() = MEGAHERTZ[number]
    }

    data class State(val available: Boolean = false, val searching: Boolean = false, val locked: Int = 0,
                     val bands: List<Band> = emptyList(), val failed: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    fun refresh() {
        val (rc, out) = run("test -x $SCRIPT && { cat $DIR/mode; echo; echo ==; cat $DIR/scan; } 2>/dev/null; test -x $SCRIPT")
        _state.value = if (rc != 0) State() else parse(out).copy(searching = _state.value.searching)
    }

    /** About a minute, the internet is interrupted meanwhile. */
    fun search() = work("scan")

    fun allBands() = work("auto")

    private fun work(command: String) {
        synchronized(this) {
            if (_state.value.searching) return
            _state.value = _state.value.copy(searching = true, failed = false)
        }
        val rc = run("sh $SCRIPT $command").first
        _state.value = _state.value.copy(searching = false)
        refresh()
        if (rc != 0) _state.value = _state.value.copy(failed = true)
    }

    companion object {
        private const val SCRIPT = "/data/adb/modules/pova_control/scripts/modem.sh"
        private const val DIR = "/data/adb/pova/modem"
        private val MEGAHERTZ = mapOf(1 to 2100, 3 to 1800, 5 to 850, 7 to 2600, 8 to 900, 20 to 800, 28 to 700,
            38 to 2600, 40 to 2300, 41 to 2500)

        internal fun parse(out: String): State {
            val mode = out.substringBefore("==").trim().split(' ')
            val bands = out.substringAfter("==", "").lines().mapNotNull { line ->
                val f = line.trim().split(' ')
                // band, band again, level, clearness, ping, loss, speed, score
                if (f.size < 8) null else Band(f[0].toIntOrNull() ?: return@mapNotNull null, f[2].toIntOrNull() ?: 0,
                    f[4].toIntOrNull() ?: 0, f[6].toDoubleOrNull() ?: 0.0)
            }
            return State(true, mode[0] == "scan", if (mode[0] == "lock") mode.getOrNull(1)?.toIntOrNull() ?: 0 else 0,
                bands.sortedByDescending { it.mbps })
        }

        private fun runRoot(command: String): Pair<Int, String> = try {
            val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            p.outputStream.close()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() to out
        } catch (e: java.io.IOException) {
            -1 to ""
        }
    }
}
