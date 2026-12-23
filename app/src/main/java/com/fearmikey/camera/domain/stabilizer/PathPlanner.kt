package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs

/**
 * Plans where the picture should point, one axis at a time, for the app's own video stabilizer
 * ("the app stabilizer"). Input: where the camera really pointed (angles, any unit) for the frame about to
 * be written and the frames after it (look-ahead). Output: the angle to show for that frame, never
 * further from the camera's than the crop allows.
 *
 * It picks the path that changes speed as little as possible inside that corridor, so a pan comes
 * out at a near-constant speed, a hold comes out still, and one flows into the other: there is no
 * "holding" or "panning" state to switch between, which is what makes stabilizers stick and leap.
 * Four costs, all quadratic, weighed per 1/30 s frame:
 *  - acceleration (the main one): speed changes;
 *  - speed: rest is preferred to drifting along with slow sway;
 *  - distance from the camera's own path: brings the picture back to the middle over seconds;
 *  - the outer part of the corridor, softly from [SOFT_EDGE] and firmly from [FIRM_EDGE], so the
 *    crop limit is approached and never hit. A final clamp guarantees it.
 */
class PathPlanner(private val tuning: Tuning = Tuning()) {

    data class Tuning(
        /** Frames of smoothing: the cost of acceleration against distance is this to the 4th power. */
        val smoothingFrames: Double = 16.0,
        /** Cost of speed against acceleration. */
        val speedCost: Double = 0.002,
        /** Extra weight of the last look-ahead frame's distance (nothing is known after it). */
        val endWeight: Double = 60.0,
        /** Cost of the outer corridor against distance, from [SOFT_EDGE] and from [FIRM_EDGE]. */
        val softCost: Double = 400.0,
        val firmCost: Double = 4e6,
    )

    // The last two angles shown and the gap between them, in 1/30 s frames.
    private var last = 0.0
    private var beforeLast = 0.0
    private var lastStep = 1.0
    private var shown = 0

    fun reset() {
        shown = 0
    }

    /**
     * The angle to show for frame 0 of the window. [camera] holds the camera's angle and [limit]
     * the largest allowed distance from it for that frame and the look-ahead frames, [step] the
     * time since the frame before in 1/30 s (step[0]: since the last planned frame). The first
     * [count] entries are used.
     */
    fun next(camera: DoubleArray, limit: DoubleArray, step: DoubleArray, count: Int = camera.size): Double {
        require(count >= 1)
        val path = solve(camera, limit, step, count)
        val angle = camera[0] + (path[0] - camera[0]).coerceIn(-limit[0], limit[0])
        beforeLast = last
        last = angle
        lastStep = step[0].coerceAtLeast(MIN_STEP)
        shown++
        return angle
    }

    private fun solve(camera: DoubleArray, limit: DoubleArray, step: DoubleArray, n: Int): DoubleArray {
        val accel = tuning.smoothingFrames.let { it * it * it * it }
        val speed = accel * tuning.speedCost
        // Symmetric system with two off-diagonals (d0, d1, d2) and right side b. Angles are taken
        // relative to the camera's in frame 0: long pans don't cost precision.
        val origin = camera[0]
        val base0 = DoubleArray(n)
        val base1 = DoubleArray(n)
        val base2 = DoubleArray(n)
        val baseB = DoubleArray(n)
        fun known(i: Int) = (if (i == -1) last else beforeLast) - origin
        fun term(weight: Double, idx: IntArray, coef: DoubleArray) {
            var fixed = 0.0
            for (k in idx.indices) if (idx[k] < 0) fixed += coef[k] * known(idx[k])
            for (k in idx.indices) {
                val i = idx[k]
                if (i < 0) continue
                baseB[i] -= weight * coef[k] * fixed
                for (m in idx.indices) {
                    when (idx[m] - i) {
                        0 -> base0[i] += weight * coef[k] * coef[m]
                        1 -> base1[i] += weight * coef[k] * coef[m]
                        2 -> base2[i] += weight * coef[k] * coef[m]
                    }
                }
            }
        }
        for (i in 0 until n) {
            val h = step[i].coerceAtLeast(MIN_STEP)
            if (i > 0 || shown > 0) term(speed, intArrayOf(i - 1, i), doubleArrayOf(-1 / h, 1 / h))
            if (i > 1 || i + shown > 1) {
                val g = (if (i == 0) lastStep else step[i - 1]).coerceAtLeast(MIN_STEP)
                term(accel, intArrayOf(i - 2, i - 1, i), doubleArrayOf(1 / g, -1 / g - 1 / h, 1 / h))
            }
        }
        val x = DoubleArray(n)
        val zone = IntArray(n)
        val a0 = DoubleArray(n)
        val a1 = DoubleArray(n)
        val a2 = DoubleArray(n)
        repeat(MAX_ROUNDS) {
            base0.copyInto(a0); base1.copyInto(a1); base2.copyInto(a2); baseB.copyInto(x)
            for (i in 0 until n) {
                val c = camera[i] - origin
                val w = if (i == n - 1) 1.0 + tuning.endWeight else 1.0
                a0[i] += w
                x[i] += w * c
                val side = if (zone[i] < 0) -1.0 else 1.0
                if (abs(zone[i]) >= 1) {
                    a0[i] += tuning.softCost
                    x[i] += tuning.softCost * (c + side * SOFT_EDGE * limit[i])
                }
                if (abs(zone[i]) >= 2) {
                    a0[i] += tuning.firmCost
                    x[i] += tuning.firmCost * (c + side * FIRM_EDGE * limit[i])
                }
            }
            solveBanded(a0, a1, a2, x)
            // Which frames sit in the outer corridor? Done once the answer stays the same.
            var changed = false
            for (i in 0 until n) {
                val off = x[i] - (camera[i] - origin)
                val z = when {
                    abs(off) > FIRM_EDGE * limit[i] -> 2
                    abs(off) > SOFT_EDGE * limit[i] -> 1
                    else -> 0
                } * (if (off < 0) -1 else 1)
                if (z != zone[i]) {
                    zone[i] = z
                    changed = true
                }
            }
            if (!changed) return x.also { for (i in 0 until n) it[i] += origin }
        }
        for (i in 0 until n) x[i] += origin
        return x
    }

    /** Solves the symmetric positive system with diagonals [d], [e], [f] in place; the answer lands in [b]. */
    private fun solveBanded(d: DoubleArray, e: DoubleArray, f: DoubleArray, b: DoubleArray) {
        val n = d.size
        for (i in 0 until n) {
            if (i + 1 < n) {
                val l = e[i] / d[i]
                d[i + 1] -= l * e[i]
                if (i + 2 < n) e[i + 1] -= l * f[i]
                b[i + 1] -= l * b[i]
            }
            if (i + 2 < n) {
                val l = f[i] / d[i]
                d[i + 2] -= l * f[i]
                b[i + 2] -= l * b[i]
            }
        }
        for (i in n - 1 downTo 0) {
            var v = b[i]
            if (i + 1 < n) v -= e[i] * b[i + 1]
            if (i + 2 < n) v -= f[i] * b[i + 2]
            b[i] = v / d[i]
        }
    }

    private companion object {
        /** Fractions of the crop limit where the path starts being pushed back, softly and firmly. */
        const val SOFT_EDGE = 0.6
        const val FIRM_EDGE = 0.92
        const val MIN_STEP = 0.1
        const val MAX_ROUNDS = 25
    }
}
