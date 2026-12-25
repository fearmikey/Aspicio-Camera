package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs

/**
 * What this phone has shown about its gyro's lateness so far, and what to do with it.
 *
 * It starts from one witness: the guided calibration ([GuidedDelay]), or a value measured beforehand for the
 * model. Everything in one guided session shares the scene and the hand, so it can be wrong as a whole, however well
 * its parts agree. Clips the app stabilizes are measured on the side: two that contradict the witness end its use,
 * [AGREE] that agree replace it.
 *
 * One value for the phone, not one per lens: on the one phone measured the main lens and the telephoto agree
 * within the tolerance. The ultra-wide seemed to differ by some ms there, so it isn't asked
 * ([GyroDelay] is only fed from 1x up); at its zoom that error is too small to see.
 *
 * Not thread-safe; plain Kotlin so the rules can be tested.
 */
class GyroDelayBook(
    /** A value measured beforehand for this phone model ([GyroClock]), used until the phone itself says otherwise. */
    private val start: Double? = null,
) {
    data class Estimate(val lateMs: Double, val plusMinus: Double, val lens: String)

    /** From clips, since the last guided calibration. */
    private val estimates = ArrayDeque<Estimate>()

    /** What the guided calibration found, null when it was never done. */
    var guidedMs: Double? = null
        private set

    private val witness: Double? get() = guidedMs ?: start

    /** Pictures that moved against our idea of the phone: wrong axes, or something still steadies them. */
    private var against = 0

    /** Wall clock of the last estimate that was tried and answered, ms. */
    var lastAnswer = 0L
        private set

    val count: Int get() = estimates.size

    private val agreed: Double?
        get() {
            if (estimates.size < AGREE) return null
            val middle = median(estimates.map { it.lateMs })
            val good = estimates.count { abs(it.lateMs - middle) <= TOLERANCE_MS }
            return middle.takeIf { good >= AGREE && good >= estimates.size * MOST }
        }

    /** What to take off the gyro's times, ms; null = not known well enough, the phone's own stabilization stays. */
    val lateMs: Double?
        get() = when {
            against >= MAX_AGAINST -> null
            agreed != null -> agreed
            else -> witness?.takeIf { w -> estimates.count { abs(it.lateMs - w) > TOLERANCE_MS } < 2 }
        }

    /** The guided calibration found [ms]: it starts afresh from there. */
    fun guided(ms: Double, now: Long) {
        guidedMs = ms
        estimates.clear()
        against = 0
        lastAnswer = now
    }

    /** The phone's own estimates agree: only an occasional look is needed. */
    val settled: Boolean get() = agreed != null && against == 0

    /** Whether to try again, at wall clock [now] (ms). */
    fun wants(now: Long): Boolean = !settled || now - lastAnswer > RECHECK_MS || now < lastAnswer

    fun add(outcome: GyroDelay.Outcome, lens: String?, now: Long) {
        when (outcome) {
            is GyroDelay.Outcome.Found -> {
                estimates.addLast(Estimate(outcome.lateMs, outcome.plusMinus, lens ?: "-"))
                while (estimates.size > KEEP) estimates.removeFirst()
                against = (against - 1).coerceAtLeast(0)
                lastAnswer = now
            }
            is GyroDelay.Outcome.Refused -> if (outcome.speaksAgainstUs) {
                against = (against + 1).coerceAtMost(MAX_AGAINST + 1)
                lastAnswer = now
            }
        }
    }

    /** For the log and the test data. */
    fun describe(): String {
        fun ms(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)
        val own = estimates.joinToString(" ") { "${ms(it.lateMs)}+-${ms(it.plusMinus)}(${it.lens})" }
        val used = lateMs
        val why = when {
            used == null && against >= MAX_AGAINST -> "the picture doesn't move as the gyro says"
            used == null && witness == null -> "not calibrated"
            used == null -> "clips disagree with it"
            agreed != null -> "measured in clips"
            guidedMs != null -> "calibrated"
            else -> "measured beforehand for this model"
        }
        return "gyro late ${used?.let(::ms) ?: "unknown"} ms: $why${guidedMs?.let { ", calibration ${ms(it)}" } ?: ""}, clips [$own]${if (against > 0) ", $against against" else ""}"
    }

    fun save(): String = listOf(VERSION, against, lastAnswer, guidedMs ?: "", estimates.joinToString(";") { "${it.lateMs},${it.plusMinus},${it.lens}" }).joinToString("|")

    /** Anything unreadable counts as nothing known. */
    fun load(text: String?) {
        val p = text?.split("|") ?: return
        if (p.size != 5 || p[0] != VERSION) return
        try {
            val read = p[4].split(";").filter { it.isNotEmpty() }.map {
                val v = it.split(",")
                Estimate(v[0].toDouble(), v[1].toDouble(), v[2])
            }
            val a = p[1].toInt()
            val t = p[2].toLong()
            val g = p[3].takeIf { it.isNotEmpty() }?.toDouble()
            estimates.clear()
            estimates += read.takeLast(KEEP)
            against = a
            lastAnswer = t
            guidedMs = g
        } catch (_: RuntimeException) {
            return
        }
    }

    companion object {
        /** Estimates that must agree, and how closely. An error of 1.5 ms leaves less shake at 10x than the phone's own Standard. */
        const val AGREE = 3
        const val TOLERANCE_MS = 1.5
        const val KEEP = 6
        private const val MOST = 0.8
        const val MAX_AGAINST = 2
        const val RECHECK_MS = 7 * 24 * 3600 * 1000L
        private const val VERSION = "2"

        private fun median(v: List<Double>): Double = v.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
    }
}
