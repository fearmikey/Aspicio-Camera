package com.fearmikey.camera.domain.stabilizer

import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

private const val STEP = 1.0 / 30
private const val ROOM = PanStabilizer.CROP / 2
private const val PORTRAIT = 9.0 / 16

/** The viewfinder's motion per frame, shares of its long side: [raw] as the camera moved, [steady] as shown, and the largest shift. */
private class Shown(val raw: DoubleArray, val steady: DoubleArray, val most: Double, val shifts: DoubleArray)

private fun rms(v: DoubleArray) = sqrt(v.sumOf { it * it } / v.size)

/** What is left after a straight line over half a second: shake, not panning. */
private fun shakeOf(v: DoubleArray): Double {
    val all = ArrayList<Double>()
    for (s in 0..v.size - 15 step 15) {
        val m = (0 until 15).sumOf { v[s + it] } / 15
        val k = (0 until 15).sumOf { (it - 7) * v[s + it] } / 280
        for (i in 0 until 15) all += v[s + i] - m - k * (i - 7)
    }
    return rms(all.toDoubleArray())
}

private fun show(gyro: GyroTrack, times: LongArray, focal: (Int) -> Double, truth: (Int) -> Double, tuning: ViewfinderSteadier.Tuning, late: Int = 0): Shown {
    val s = ViewfinderSteadier(gyro, tuning)
    val out = ViewfinderSteadier.Shift()
    val shift = DoubleArray(times.size) { i ->
        s.view(FrameView(times[i], 0, 0, focal(i) * 1920), 1920)
        s.show(times[(i - late).coerceAtLeast(0)], ROOM * PORTRAIT, ROOM, out)
        out.right
    }
    val raw = DoubleArray(times.size - 1) { -(truth(it + 1) - truth(it)) * focal(it + 1) }
    return Shown(raw, DoubleArray(raw.size) { raw[it] + shift[it + 1] - shift[it] }, shift.maxOf(::abs), shift)
}

private fun simulated(zoom: Double, pan: PanSimulation.Pan, shake: PanSimulation.Shake, tuning: ViewfinderSteadier.Tuning, seed: Int, late: Int = 0): Shown {
    val focal = PanSimulation.FOCAL_10X * zoom / 10
    val a = PanSimulation.axis(8.0, pan, shake, PanSimulation.Errors(latencyMs = 1.0), focal, Random(seed))
    // Frames and gyro at the same moments: the track only hands the angles through.
    val gyro = GyroTrack()
    val times = LongArray(a.gyro.size) { 1_000_000_000L + Math.round(it * STEP * 1e9) }
    for (i in times.indices) {
        val rate = if (i == 0) 0.0 else (a.gyro[i] - a.gyro[i - 1]) / STEP
        // A constant rate over the step gives exactly the step's angle.
        gyro.add((if (i == 0) times[0] - 2_000_000 else times[i - 1] + 1), 0f, -rate.toFloat(), 0f)
        gyro.add(times[i], 0f, -rate.toFloat(), 0f)
    }
    return show(gyro, times, { focal / 1920 }, { a.picture[it] }, tuning, late)
}

/** How much the viewfinder is steadied, and how far it trails a pan. [clips]: phone test data, for a real hand. */
fun viewfinder(clips: List<File>) {
    val tunings = listOf(0.12, 0.2, 0.25, 0.35, 0.5).map { ViewfinderSteadier.Tuning(followSeconds = it) } + ViewfinderSteadier.Tuning(marginShare = 0.4) + ViewfinderSteadier.Tuning(marginShare = 0.9)
    println("Shake left in the viewfinder (100 % = as the camera moves); largest shift and its rest 0.3 s after a pan stops, % of the long side")
    for (t in tunings) {
        println("\n$t${if (t == ViewfinderSteadier.Tuning()) "  <- the app's" else ""}")
        for ((name, zoom, shake) in listOf(
            Triple("held, 1x", 1.0, PanSimulation.Shake()), Triple("walking, 1x", 1.0, PanSimulation.Shake(walkDegS = 8.0)),
            Triple("held, 5x", 5.0, PanSimulation.Shake()), Triple("held, 10x", 10.0, PanSimulation.Shake()),
        )) {
            val r = List(12) { simulated(zoom, PanSimulation.hold, shake, t, 100 + it) }
            val late = List(12) { simulated(zoom, PanSimulation.hold, shake, t, 100 + it, late = 1) }
            println("  %-12s %3.0f %%  largest shift %.1f  (with each correction a frame late: %3.0f %%)".format(name, r.sumOf { shakeOf(it.steady) } / r.sumOf { shakeOf(it.raw) } * 100, r.maxOf { it.most } * 100, late.sumOf { shakeOf(it.steady) } / late.sumOf { shakeOf(it.raw) } * 100))
        }
        for ((name, zoom, px) in listOf(Triple("pan, 1x", 1.0, 20.0), Triple("pan, 10x", 10.0, 30.0))) {
            val r = List(12) { simulated(zoom, PanSimulation.holdPanHold(px), PanSimulation.Shake(), t, 100 + it) }
            println("  %-12s trails by %.1f, 0.3 s after the stop %.1f; fastest frame %.2f (camera %.2f)".format(name, r.map { it.most }.average() * 100,
                r.map { abs(it.shifts[(5.7 * 30).toInt()]) }.average() * 100, r.maxOf { s -> s.steady.maxOf(::abs) } * 100, r.maxOf { s -> s.raw.maxOf(::abs) } * 100))
        }
        for (f in clips) {
            val gyro = GyroTrack(1 shl 18)
            val views = ArrayList<FrameView>()
            GZIPInputStream(f.inputStream()).bufferedReader().forEachLine { l ->
                val p = l.split(" ")
                if (p[0] == "G") gyro.add(p[1].toLong() - 2_600_000, p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                if (p[0] == "F") views += FrameView(p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4].toDouble(), zoom = p[7].toFloat())
            }
            val d = DoubleArray(3)
            val still = views.sortedBy { it.startNanos }.distinctBy { it.startNanos }.filter { gyro.rotationAt(it.middleNanos, d) }
            val truth = still.map { gyro.rotationAt(it.startNanos, d); -d[1] }
            val r = show(gyro, LongArray(still.size) { still[it].startNanos }, { still[it].focalPx / 1920 }, { truth[it] }, t)
            println("  real hand, ${still.minOf { it.zoom }}-${still.maxOf { it.zoom }}x, ${still.size / 30} s: shake left %.0f %%, largest shift %.1f".format(shakeOf(r.steady) / shakeOf(r.raw) * 100, r.most * 100))
        }
    }
}
