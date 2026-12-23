package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds how late a phone stamps its gyro samples against its camera frames ([GyroClock]) by comparing
 * how far the picture moved from frame to frame with how far the phone turned, for every delay that
 * could be. Only valid for frames that nothing else has steadied: electronic and optical stabilization off.
 *
 * It refuses rather than guesses. The same comparison shows whether the gyro's axes are where
 * [PictureAxes] puts them: the picture has to move as far, and in the direction, the gyro says.
 */
object GyroDelay {
    /** The picture's movement between two frames. */
    class Step(
        /** Middle of the exposure of the picture's center in both frames, camera clock. */
        val from: Long, val to: Long,
        /** Of the picture's center, pixels right and down. */
        val dx: Double, val dy: Double,
        /** Clockwise, radians. */
        val turn: Double,
        val pxPerRad: Double,
    )

    /** Rotation around the picture's right, down and forward axes since any fixed moment; false = no samples then. */
    fun interface Rotation {
        fun at(nanos: Long, out: DoubleArray): Boolean
    }

    sealed interface Outcome {
        /** [lateMs] with its 95% interval of +-[plusMinus]. [gain]: picture movement over what the gyro says. */
        data class Found(
            val lateMs: Double, val plusMinus: Double, val gain: Double, val steps: Int, val explained: Double,
            /** From the movement in one direction alone. */
            val upDownMs: Double = lateMs, val sidewaysMs: Double = lateMs,
            val upDownGain: Double = gain, val sidewaysGain: Double = gain,
        ) : Outcome
        /** [speaksAgainstUs]: not just no answer, but a sign that correcting by this gyro would go wrong. */
        data class Refused(val reason: Reason, val detail: String = "", val speaksAgainstUs: Boolean = false) : Outcome
    }

    enum class Reason {
        /** Not enough to go by: says nothing about the phone. */
        FEW_STEPS, STILL, PICTURE_DISAGREES, AMBIGUOUS, UNSURE,
        /** It moves too much or too little for the turn: a subject close by, or something steadies it. */
        AMOUNT,
        /** The picture clearly follows the gyro, but in other directions than the phone's description says. */
        AXES,
    }

    const val MIN_MS = -60
    const val MAX_MS = 100
    const val MIN_STEPS = 90
    /** An estimate must be this sure of itself. */
    const val MAX_PLUS_MINUS = 1.0
    /** Share of the picture's fast movement the gyro has to explain, per direction. */
    private const val MIN_EXPLAINED = 0.8
    /** Half-width of the running mean taken off both sides, steps: slow drift is the hand moving sideways, not turning. */
    private const val SMOOTH = 7

    fun estimate(steps: List<Step>, rotation: Rotation): Outcome = estimate(steps, MAX_PLUS_MINUS, rotation)

    /** Refuses what is less sure of itself than [maxPlusMinus]. */
    fun estimate(steps: List<Step>, maxPlusMinus: Double, rotation: Rotation): Outcome {
        val n = steps.size
        if (n < MIN_STEPS) return Outcome.Refused(Reason.FEW_STEPS, "$n")
        val runs = runs(steps)
        // Picture movement in radians, as the camera would have to turn for it: (up/down, sideways, roll).
        val seen = arrayOf(
            DoubleArray(n) { steps[it].dy / steps[it].pxPerRad },
            DoubleArray(n) { -steps[it].dx / steps[it].pxPerRad },
            DoubleArray(n) { -steps[it].turn },
        ).also { s -> s.forEach { fast(it, runs) } }
        val weight = DoubleArray(n) { 1.0 }
        fun turned(ms: Double): Array<DoubleArray>? {
            val late = (ms * 1e6).toLong()
            val a = DoubleArray(3)
            val b = DoubleArray(3)
            val out = Array(3) { DoubleArray(n) }
            for (i in 0 until n) {
                if (!rotation.at(steps[i].from + late, a) || !rotation.at(steps[i].to + late, b)) return null
                for (k in 0..2) out[k][i] = b[k] - a[k]
            }
            out.forEach { fast(it, runs) }
            return out
        }

        var best: Fit? = null
        var curve = DoubleArray(0)
        val each = Array(2) { DoubleArray(MAX_MS - MIN_MS + 1) }
        repeat(3) { round ->
            curve = DoubleArray(MAX_MS - MIN_MS + 1) { k ->
                val fit = turned((k + MIN_MS).toDouble())?.let { fit(it, seen, weight) }
                for (a in 0..1) each[a][k] = fit?.left?.get(a) ?: Double.NaN
                fit?.cost ?: Double.NaN
            }
            val k = curve.indices.filter { !curve[it].isNaN() }.minByOrNull { curve[it] } ?: return Outcome.Refused(Reason.FEW_STEPS, "gyro gaps")
            val ms = lowest(curve, k)
            val t = turned(ms) ?: return Outcome.Refused(Reason.FEW_STEPS, "gyro gaps")
            best = fit(t, seen, weight).also { it.ms = ms; it.turned = t }
            if (round < 2) best.reweigh(seen, weight)
        }
        val f = best!!
        val total = DoubleArray(2) { a -> weighted(seen[a], weight) }
        val move = DoubleArray(2) { a -> sqrt(weighted(f.turned[a], weight) / weight.sum()) }
        if (move.min() < MIN_MOVE) return Outcome.Refused(Reason.STILL, "%.2f mrad".format(java.util.Locale.ROOT, move.min() * 1e3))
        val explained = DoubleArray(2) { a -> 1 - f.left[a] / total[a] }
        val used = weight.count { it > 0.2 }
        if (explained.min() < MIN_EXPLAINED || used < n * 0.7) {
            return Outcome.Refused(Reason.PICTURE_DISAGREES, "explains %.2f / %.2f, %d of %d steps agree".format(java.util.Locale.ROOT, explained[0], explained[1], used, n))
        }
        // Another delay that fits nearly as well (a very even tremor, or too slow a movement)?
        val near = f.ms.roundToInt() - MIN_MS
        for (k in curve.indices) {
            if (abs(k - near) > CLEAR_MS && !curve[k].isNaN() && curve[k] < CLEARLY_WORSE * f.cost) {
                return Outcome.Refused(Reason.AMBIGUOUS, "%.0f ms fits nearly as well as %.1f".format(java.util.Locale.ROOT, (k + MIN_MS).toDouble(), f.ms))
            }
        }
        if (near <= CLEAR_MS || near >= curve.size - 1 - CLEAR_MS) return Outcome.Refused(Reason.AMBIGUOUS, "at the end of the range: %.0f ms".format(java.util.Locale.ROOT, f.ms))
        val m = f.map
        val straight = m[0] in GAIN && m[3] in GAIN && abs(m[1]) < MAX_CROSS && abs(m[2]) < MAX_CROSS
        val roll = rollGain(f.turned[2], seen[2], weight)
        if (!straight || (roll != null && roll !in ROLL_GAIN)) {
            val turnedOver = m[0] < 0 || m[3] < 0 || abs(m[1]) > abs(m[0]) || abs(m[2]) > abs(m[3]) || (roll != null && roll < 0)
            return Outcome.Refused(if (turnedOver) Reason.AXES else Reason.AMOUNT, "up/down %.2f %.2f, sideways %.2f %.2f, roll %s".format(java.util.Locale.ROOT, m[0], m[1], m[2], m[3], roll?.let { "%.2f".format(java.util.Locale.ROOT, it) } ?: "?"),
                // Too much is only a subject close by; far too little means something still steadies the picture.
                speaksAgainstUs = turnedOver || minOf(m[0], m[3]) < STEADIED)
        }
        val plusMinus = interval(f, seen, weight, turned(f.ms - 1) ?: f.turned, turned(f.ms + 1) ?: f.turned)
        if (plusMinus > maxPlusMinus) return Outcome.Refused(Reason.UNSURE, "%.1f ms +-%.1f".format(java.util.Locale.ROOT, f.ms, plusMinus))
                val single = each.map { c -> lowest(c, c.indices.filter { !c[it].isNaN() }.minBy { c[it] }) }
        return Outcome.Found(f.ms, plusMinus, (m[0] + m[3]) / 2, n, explained.min(), single[0], single[1], m[0], m[3])
    }

    /** The delay at the bottom of [curve] around index [k], between the whole milliseconds. */
    private fun lowest(curve: DoubleArray, k: Int): Double {
        val ms = (k + MIN_MS).toDouble()
        if (k == 0 || k == curve.size - 1 || curve[k - 1].isNaN() || curve[k + 1].isNaN()) return ms
        val bend = curve[k - 1] - 2 * curve[k] + curve[k + 1]
        return if (bend > 0) ms + ((curve[k - 1] - curve[k + 1]) / 2 / bend).coerceIn(-1.0, 1.0) else ms
    }

    /** Smallest movement worth looking at: rms per step, radians, after the slow part is off (0.3 degrees per second at 30 fps). */
    private const val MIN_MOVE = 1.7e-4
    private const val CLEAR_MS = 10
    private const val CLEARLY_WORSE = 2.0
    private val GAIN = 0.85..1.15
    private val ROLL_GAIN = 0.6..1.4
    private const val MAX_CROSS = 0.12
    private const val STEADIED = 0.7
    private const val BLIND_MS = 0.3

    /** Seen = [map] x turned, per direction; [left]: weighted squares left over. */
    private class Fit(val map: DoubleArray, val left: DoubleArray) {
        var ms = 0.0
        lateinit var turned: Array<DoubleArray>
        val cost get() = left[0] + left[1]

        fun off(i: Int, axis: Int, seen: Array<DoubleArray>, turned: Array<DoubleArray> = this.turned) =
            seen[axis][i] - map[2 * axis] * turned[0][i] - map[2 * axis + 1] * turned[1][i]

        /** Steps the common movement doesn't fit (something passed through the picture) lose their say. */
        fun reweigh(seen: Array<DoubleArray>, weight: DoubleArray) {
            val off = DoubleArray(weight.size) { i -> sqrt(off(i, 0, seen).let { it * it } + off(i, 1, seen).let { it * it }) }
            val limit = 4.7 * 1.2 * off.sorted()[off.size / 2]
            for (i in weight.indices) weight[i] = if (limit <= 0) 1.0 else (1 - (off[i] / limit).let { it * it }).coerceAtLeast(0.0).let { it * it }
        }
    }

    private fun weighted(v: DoubleArray, w: DoubleArray): Double {
        var s = 0.0
        for (i in v.indices) s += w[i] * v[i] * v[i]
        return s
    }

    private fun dot(a: DoubleArray, b: DoubleArray, w: DoubleArray): Double {
        var s = 0.0
        for (i in a.indices) s += w[i] * a[i] * b[i]
        return s
    }

    private fun fit(turned: Array<DoubleArray>, seen: Array<DoubleArray>, w: DoubleArray): Fit {
        val aa = dot(turned[0], turned[0], w)
        val bb = dot(turned[1], turned[1], w)
        val ab = dot(turned[0], turned[1], w)
        val det = (aa * bb - ab * ab).coerceAtLeast(1e-30)
        val map = DoubleArray(4)
        val left = DoubleArray(2)
        for (axis in 0..1) {
            val a = dot(turned[0], seen[axis], w)
            val b = dot(turned[1], seen[axis], w)
            map[2 * axis] = (bb * a - ab * b) / det
            map[2 * axis + 1] = (aa * b - ab * a) / det
            left[axis] = (weighted(seen[axis], w) - map[2 * axis] * a - map[2 * axis + 1] * b).coerceAtLeast(1e-30)
        }
        return Fit(map, left)
    }

    /** Null when the picture's turn is too small or too noisy to say. */
    private fun rollGain(turned: DoubleArray, seen: DoubleArray, w: DoubleArray): Double? {
        val t = weighted(turned, w)
        val s = weighted(seen, w)
        val both = dot(turned, seen, w)
        if (t <= 0 || s <= 0 || both * both / (t * s) < 0.5) return null
        return both / t
    }

    /**
     * 95% interval: how much the delay could shift, from how the leftovers of half-second stretches pull at it
     * (neighboring steps err together, so single steps would look too sure).
     */
    private fun interval(f: Fit, seen: Array<DoubleArray>, w: DoubleArray, before: Array<DoubleArray>, after: Array<DoubleArray>): Double {
        val n = w.size
        // How the picture's movement would change with the delay, less what other gains and axes could imitate: in
        // an even circle a delay looks exactly like a turned sensor, and nothing is left to go by.
        val slopes = Array(2) { axis ->
            DoubleArray(n) { i -> (0..1).sumOf { k -> f.map[2 * axis + k] * (after[k][i] - before[k][i]) / 2 } }
        }
        val imitated = fit(f.turned, slopes, w)
        var bend = 0.0
        val pulls = ArrayList<Double>()
        var pull = 0.0
        for (i in 0 until n) {
            for (axis in 0..1) {
                val slope = imitated.off(i, axis, slopes, f.turned)
                bend += w[i] * slope * slope
                pull += w[i] * slope * f.off(i, axis, seen)
            }
            if (i % 15 == 14 || i == n - 1) {
                pulls += pull
                pull = 0.0
            }
        }
        if (bend <= 0) return Double.MAX_VALUE
        val groups = pulls.size
        val own = 2.1 * sqrt(pulls.sumOf { it * it } * groups / (groups - 1.0)) / bend
        // What the leftovers can't show: exposure and readout aren't exactly as reported. In simulations with
        // a known delay (tools/pan-harness) 95% of the errors stay within this.
        return sqrt(4 * own * own + BLIND_MS * BLIND_MS)
    }

    /** Stretches of steps that follow each other. */
    private fun runs(steps: List<Step>): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = 0
        for (i in 1..steps.size) if (i == steps.size || steps[i].from != steps[i - 1].to) {
            out += start until i
            start = i
        }
        return out
    }

    /** Takes the running mean off, stretch by stretch. */
    private fun fast(v: DoubleArray, runs: List<IntRange>) {
        val copy = v.copyOf()
        for (r in runs) for (i in r) {
            val half = minOf(SMOOTH, i - r.first, r.last - i)
            val from = if (half < SMOOTH) maxOf(r.first, i - SMOOTH) else i - SMOOTH
            val to = if (half < SMOOTH) minOf(r.last, i + SMOOTH) else i + SMOOTH
            var s = 0.0
            for (k in from..to) s += copy[k]
            v[i] = copy[i] - s / (to - from + 1)
        }
    }
}
