package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The guided calibration: the user moves the phone on purpose for some seconds, and this measures the gyro's lateness
 * ([GyroDelay]) from it, again and again until at least [AGREE] measurements agree and are sure enough together, or the
 * time is up. It also says what is wrong right now, so the screen can tell the user. Always searches the whole range,
 * whatever is known already.
 *
 * Measurements of one session are not independent: with a subject close by they agree within 0.4 ms and can all be
 * 3 ms off, since the hand also carries the phone along (tools/pan-harness, run.sh guided). What shows that
 * is a difference between the directions, so up/down and sideways have to give the same delay and the same amount of
 * movement. And [GyroDelayBook] counts a session as one witness, not as three.
 *
 * Plain Kotlin and one thread: tools/pan-harness and the unit tests run what the app runs.
 */
class GuidedDelay(private val rotation: GyroDelay.Rotation) {
    /** What would help most right now. */
    enum class Hint { NONE, DARK, DETAIL, MOVE_MORE, MOVE_SLOWER, UP_AND_DOWN, SIDE_TO_SIDE, OTHERS_MOVE, TOO_CLOSE }

    /** One camera frame. */
    class Frame(
        val nanos: Long,
        /** From the frame before to this one; null when the movement couldn't be followed. */
        val step: GyroDelay.Step?,
        /** Places with enough detail to follow. */
        val blocks: Int,
        val exposureNanos: Long,
        /** Neither the lens nor the camera steadied it. */
        val unsteadied: Boolean,
        /** 1 / meters the lens is focused at; null when the phone doesn't say or only guesses. */
        val diopters: Float? = null,
    )

    sealed interface State {
        data class Measuring(val progress: Float, val hint: Hint) : State
        data class Done(val lateMs: Double, val plusMinus: Double, val estimates: List<GyroDelay.Outcome.Found>) : State
        /** [hint]: what was in the way most of the time. */
        data class Failed(val hint: Hint) : State
    }

    private val steps = ArrayList<GyroDelay.Step>()
    private val found = ArrayList<GyroDelay.Outcome.Found>()
    private var start = 0L
    private var progress = 0f
    private var everUnsteadied = false

    /** The last second: what was wrong with each frame, and how fast the phone turned (up/down, sideways). */
    private val recent = ArrayDeque<Pair<Hint, DoubleArray>>()
    private val inTheWay = IntArray(Hint.entries.size)
    private var said = Hint.NONE
    private var saidUntil = 0L

    /** For the log and the test data. */
    val notes = ArrayList<String>()

    fun frame(f: Frame): State {
        if (start == 0L) start = f.nanos
        val turn = f.step?.let(::rate)
        val problem = when {
            f.exposureNanos > MAX_EXPOSURE_NS -> Hint.DARK
            turn != null && maxOf(abs(turn[0]), abs(turn[1])) > FAST -> Hint.MOVE_SLOWER
            f.blocks < MIN_BLOCKS -> Hint.DETAIL
            f.diopters != null && f.diopters > NEAR_DIOPTERS -> Hint.TOO_CLOSE
            else -> Hint.NONE
        }
        recent.addLast(problem to (turn ?: DoubleArray(2)))
        while (recent.size > 30) recent.removeFirst()

        // Phones only estimate the distance: between one and two meters it is worth a word, not a refusal.
        val usable = problem == Hint.NONE || (problem == Hint.TOO_CLOSE && f.diopters!! <= TOO_NEAR_DIOPTERS)
        if (f.step != null && f.unsteadied && usable) steps += f.step
        if (f.unsteadied) everUnsteadied = true
        // Asked to stop steadying, some cameras may not: nothing can be measured then.
        if (!everUnsteadied && f.nanos - start > UNSTEADIED_NS) {
            notes += "the camera keeps steadying the picture"
            return State.Failed(Hint.NONE)
        }
        if (steps.size >= WINDOW) {
            val o = GyroDelay.estimate(steps, MAX_EACH_MS, rotation)
            val oneWay = lopsided()
            steps.clear()
            judge(o, oneWay, f.nanos)
            agreed()?.let { return it }
        }
        val hint = hint(f.nanos)
        inTheWay[hint.ordinal]++
        if (f.nanos - start > LONGEST_NS) return State.Failed(worst())
        progress = maxOf(progress, ((best().size * WINDOW + steps.size).toFloat() / (AGREE * WINDOW)).coerceAtMost(0.99f))
        return State.Measuring(progress, hint)
    }

    private fun judge(o: GyroDelay.Outcome, oneWay: Hint, now: Long) {
        notes += when (o) {
            is GyroDelay.Outcome.Found -> "%.2f ms +-%.2f (up/down %.2f, sideways %.2f), gain %.3f".format(java.util.Locale.ROOT, o.lateMs, o.plusMinus, o.upDownMs, o.sidewaysMs, o.gain)
            is GyroDelay.Outcome.Refused -> "refused, ${o.reason}: ${o.detail}"
        }
        val hint = when (o) {
            is GyroDelay.Outcome.Found -> {
                found += o
                return
            }
            is GyroDelay.Outcome.Refused -> when (o.reason) {
                GyroDelay.Reason.STILL -> Hint.MOVE_MORE
                GyroDelay.Reason.PICTURE_DISAGREES -> Hint.OTHERS_MOVE
                GyroDelay.Reason.AMOUNT -> Hint.TOO_CLOSE
                // Moved enough and seen well, but it doesn't add up: one direction is missing, or somebody walks through.
                GyroDelay.Reason.AMBIGUOUS, GyroDelay.Reason.UNSURE -> if (oneWay != Hint.NONE) oneWay else Hint.OTHERS_MOVE
                else -> Hint.NONE
            }
        }
        inTheWay[hint.ordinal] += WINDOW
        said = hint
        saidUntil = now + 4_000_000_000L
    }

    /** The largest group of measurements that agree. */
    private fun best(): List<GyroDelay.Outcome.Found> =
        found.map { a -> found.filter { abs(it.lateMs - a.lateMs) <= TOLERANCE_MS } }.maxByOrNull { it.size }.orEmpty()

    private fun agreed(): State.Done? {
        val b = best()
        if (b.size < AGREE || b.size < found.size * 0.7) return null
        val sure = b.sumOf { 1 / (it.plusMinus * it.plusMinus) }
        fun mean(v: (GyroDelay.Outcome.Found) -> Double) = b.sumOf { v(it) / (it.plusMinus * it.plusMinus) } / sure
        if (1 / sqrt(sure) > MAX_TOGETHER_MS) return null
        val ms = mean { it.lateMs }
        val apart = abs(mean { it.upDownMs } - mean { it.sidewaysMs })
        val gains = abs(mean { it.upDownGain } - mean { it.sidewaysGain })
        if (apart > DIRECTIONS_MS || gains > DIRECTIONS_GAIN) {
            notes += "not used: the two directions differ by %.1f ms and %.2f".format(java.util.Locale.ROOT, apart, gains)
            inTheWay[Hint.TOO_CLOSE.ordinal] += WINDOW
            said = Hint.TOO_CLOSE
            saidUntil = Long.MAX_VALUE
            return null
        }
        return State.Done(ms, 1 / sqrt(sure), b)
    }

    /** Radians per second around the picture's right and down axes. */
    private fun rate(s: GyroDelay.Step): DoubleArray? {
        val a = DoubleArray(3)
        val b = DoubleArray(3)
        if (s.to <= s.from || !rotation.at(s.from, a) || !rotation.at(s.to, b)) return null
        val dt = (s.to - s.from) / 1e9
        return doubleArrayOf((b[0] - a[0]) / dt, (b[1] - a[1]) / dt)
    }

    private fun hint(now: Long): Hint {
        if (recent.size < 20) return Hint.NONE
        for (h in listOf(Hint.DARK, Hint.MOVE_SLOWER, Hint.DETAIL, Hint.TOO_CLOSE)) if (recent.count { it.first == h } * 2 > recent.size) return h
        fun rms(axis: Int): Double {
            val mean = recent.sumOf { it.second[axis] } / recent.size
            return sqrt(recent.sumOf { (it.second[axis] - mean).let { d -> d * d } } / recent.size)
        }
        val upDown = rms(0)
        val sideways = rms(1)
        return when {
            maxOf(upDown, sideways) < SLOW -> Hint.MOVE_MORE
            now < saidUntil && said != Hint.NONE -> said
            else -> Hint.NONE
        }.let { h ->
            // Moving one way only is fine for a second, not for the whole measurement.
            if (h != Hint.NONE || steps.size < WINDOW / 2) h else lopsided()
        }
    }

    private fun lopsided(): Hint {
        var u = 0.0
        var s = 0.0
        for (x in steps) rate(x)?.let { u += it[0] * it[0]; s += it[1] * it[1] }
        return when {
            u < s / 25 -> Hint.UP_AND_DOWN
            s < u / 25 -> Hint.SIDE_TO_SIDE
            else -> Hint.NONE
        }
    }

    private fun worst(): Hint = Hint.entries.filter { it != Hint.NONE && inTheWay[it.ordinal] > 60 }.maxByOrNull { inTheWay[it.ordinal] } ?: Hint.NONE

    companion object {
        /** Frames per measurement: 4 s at 30 fps. */
        const val WINDOW = 120
        const val AGREE = 3
        const val TOLERANCE_MS = 1.0
        /** How sure each measurement and all of them together have to be, and how far the two directions may be apart. */
        private const val MAX_EACH_MS = 2.0
        private const val MAX_TOGETHER_MS = 0.7
        private const val DIRECTIONS_MS = 1.0
        private const val DIRECTIONS_GAIN = 0.06
        const val LONGEST_NS = 45_000_000_000L
        /** For [GyroTrack]: the whole session at 200 per second, since one measurement may span many bad seconds. */
        const val GYRO_SAMPLES = 16_384
        const val MAX_EXPOSURE_NS = 25_000_000L
        private const val UNSTEADIED_NS = 5_000_000_000L
        /** Two meters and one meter. */
        private const val NEAR_DIOPTERS = 0.5f
        private const val TOO_NEAR_DIOPTERS = 1f
        private const val MIN_BLOCKS = 12
        /** 60 and 3 degrees per second. */
        private const val FAST = 1.05
        private const val SLOW = 0.052
    }
}
