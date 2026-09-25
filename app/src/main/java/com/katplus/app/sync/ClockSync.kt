package com.katplus.app.sync

/**
 * NTP-style offset estimate (peerClock - myClock) from ping/pong samples.
 * Keeps the last [window] samples and trusts the one with the smallest RTT:
 * queueing delay only ever inflates RTT asymmetrically, so the fastest round
 * trip carries the least error.
 */
class ClockSync(private val window: Int = 8, private val maxRttMs: Long = 1_000L) {
    data class Sample(val offsetMs: Long, val rttMs: Long)

    private val samples = ArrayDeque<Sample>()
    private var seedOffset: Long? = null

    @Synchronized
    fun seed(offsetMs: Long) {
        seedOffset = offsetMs
    }

    /** Returns false when the sample is rejected (negative or too large RTT). */
    @Synchronized
    fun addSample(t0: Long, t1: Long, t2: Long, t3: Long): Boolean {
        val s = compute(t0, t1, t2, t3)
        if (s.rttMs < 0 || s.rttMs > maxRttMs) return false
        samples.addLast(s)
        while (samples.size > window) samples.removeFirst()
        return true
    }

    @get:Synchronized
    val offsetMs: Long
        get() = samples.minByOrNull { it.rttMs }?.offsetMs ?: seedOffset ?: 0L

    @get:Synchronized
    val rttMs: Long?
        get() = samples.minByOrNull { it.rttMs }?.rttMs

    @get:Synchronized
    val hasSamples: Boolean
        get() = samples.isNotEmpty()

    companion object {
        fun compute(t0: Long, t1: Long, t2: Long, t3: Long): Sample {
            // Halving the sum (not each term) keeps odd sums from losing 1 ms twice.
            val offset = Math.floorDiv((t1 - t0) + (t2 - t3), 2L)
            val rtt = (t3 - t0) - (t2 - t1)
            return Sample(offset, rtt)
        }
    }
}
