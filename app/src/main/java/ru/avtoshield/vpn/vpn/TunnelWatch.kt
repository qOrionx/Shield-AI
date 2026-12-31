package ru.avtoshield.vpn.vpn

/**
 * Notices a tunnel that is on, but passes nothing, so that the service starts it again by itself: the people who
 * use the application must not have to know what to press. Servers are replaced elsewhere (BrainController), this
 * is the last resort for everything else. It only decides, the service acts.
 *
 * Silence alone means nothing: a phone nobody uses is silent too. Only applications that keep sending and get
 * nothing at all tell about the trouble.
 */
internal class TunnelWatch {
    /** One direction pair of counters, looked at together: what applications send and what comes back. */
    private class Counter(val least: Long) {
        private var sent = -1L
        private var received = -1L
        private var since = 0L
        private var start = 0L
        private var looks = 0

        fun forget() { sent = -1L; received = -1L; looks = 0 }

        fun silent(nowMs: Long, sentNow: Long, receivedNow: Long): Boolean {
            if (sentNow < 0 || receivedNow < 0) { forget(); return false }
            if (sent < 0 || receivedNow != received || sentNow < sent) {
                since = nowMs
                start = sentNow
                looks = 0
            } else if (sentNow > sent) looks++
            sent = sentNow
            received = receivedNow
            return looks >= LOOKS && sentNow - start >= least && nowMs - since >= SILENCE_MS
        }
    }

    /** Packets of the network interface: the core answers most of them itself, even without any connection. */
    private val tunnel = Counter(least = 10)
    /** Bytes the core has passed on: the interface is alive, but nothing comes from outside. A few bytes may be a search for a TV. */
    private val outside = Counter(least = 3_000)
    private var restarts = 0
    private var restartedAt = 0L

    /** The screen was off or the network has changed: what was before says nothing. */
    @Synchronized
    fun forget() {
        tunnel.forget()
        outside.forget()
    }

    /** True when it is time to start again. Counters that cannot be read are negative. */
    @Synchronized
    fun look(nowMs: Long, packetsOut: Long, packetsIn: Long, bytesOut: Long, bytesIn: Long): Boolean {
        val dead = tunnel.silent(nowMs, packetsOut, packetsIn)
        val deaf = outside.silent(nowMs, bytesOut, bytesIn)
        if (restarts > 0 && nowMs - restartedAt > CALM_MS && !dead && !deaf) restarts = 0
        return (dead || deaf) && mayRestart(nowMs)
    }

    /** A restart that did not help is not repeated at once: the pauses grow up to half an hour. */
    @Synchronized
    fun mayRestart(nowMs: Long): Boolean =
        restarts == 0 || nowMs - restartedAt >= PAUSES_MS[(restarts - 1).coerceAtMost(PAUSES_MS.lastIndex)]

    @Synchronized
    fun restarted(nowMs: Long) {
        restarts++
        restartedAt = nowMs
        forget()
    }

    companion object {
        const val LOOK_MS = 15_000L
        private const val LOOKS = 3
        private const val SILENCE_MS = 45_000L
        private const val CALM_MS = 60 * 60_000L
        private val PAUSES_MS = longArrayOf(3 * 60_000L, 10 * 60_000L, 30 * 60_000L)
    }
}
