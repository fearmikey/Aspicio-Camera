package com.fearmikey.camera.domain.stabilizer

/**
 * The phone's rotation over time from gyro samples: the running sum of rotation speed around the
 * device's x, y and z axes. Written by the sensor thread, read by the stabilizer's GL thread.
 * Summing the axes separately is exact enough here: only differences of a few degrees between
 * nearby moments are ever used.
 */
class GyroTrack(private val capacity: Int = 4096) {
    private val time = LongArray(capacity)
    private val rate = Array(3) { DoubleArray(capacity) }
    private val sum = Array(3) { DoubleArray(capacity) }
    private var count = 0L

    /** One sample: rad/s at [nanos] (SensorEvent). Out-of-order samples are dropped. */
    @Synchronized
    fun add(nanos: Long, x: Float, y: Float, z: Float) {
        val i = (count % capacity).toInt()
        val prev = ((count - 1 + capacity) % capacity).toInt()
        if (count > 0 && nanos <= time[prev]) return
        val v = doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())
        // Across a gap nothing is known: the rotation is taken as standing still.
        val dt = if (count == 0L || nanos - time[prev] > MAX_GAP_NS) 0.0 else (nanos - time[prev]) / 1e9
        for (a in 0..2) {
            sum[a][i] = if (count == 0L) 0.0 else sum[a][prev] + (rate[a][prev] + v[a]) / 2 * dt
            rate[a][i] = v[a]
        }
        time[i] = nanos
        count++
    }

    /**
     * The summed rotation (x, y, z) at [nanos] into [out]. False when no samples cover that moment
     * (then the nearest known rotation is given, so nothing jumps).
     */
    @Synchronized
    fun rotationAt(nanos: Long, out: DoubleArray): Boolean {
        if (count == 0L) {
            out.fill(0.0)
            return false
        }
        val oldest = maxOf(0L, count - capacity)
        var lo = oldest
        var hi = count - 1
        fun t(i: Long) = time[(i % capacity).toInt()]
        if (nanos <= t(lo)) return copy(lo, out) && nanos == t(lo)
        if (nanos >= t(hi)) return copy(hi, out) && nanos - t(hi) <= MAX_GAP_NS
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (t(mid) <= nanos) lo = mid else hi = mid
        }
        val a = (lo % capacity).toInt()
        val b = (hi % capacity).toInt()
        val gap = time[b] - time[a]
        if (gap > MAX_GAP_NS) return copy(lo, out) && false
        val s = (nanos - time[a]) / 1e9
        val u = (nanos - time[a]).toDouble() / gap
        for (k in 0..2) out[k] = sum[k][a] + rate[k][a] * s + (rate[k][b] - rate[k][a]) * u * s / 2
        return true
    }

    private fun copy(i: Long, out: DoubleArray): Boolean {
        for (k in 0..2) out[k] = sum[k][(i % capacity).toInt()]
        return true
    }

    companion object {
        /** Longer silence than this between samples (5 ms apart normally) counts as no data. */
        const val MAX_GAP_NS = 50_000_000L
    }
}
