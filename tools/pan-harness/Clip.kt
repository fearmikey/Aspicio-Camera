package com.fearmikey.camera.domain.stabilizer

import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt

/** A clip's test data (ClipTrace) read back, planned again with the current code, and checked against the video. */
private class Clip(file: File) {
    val gyro = GyroTrack(1 shl 18)
    val views = ArrayList<FrameView>()
    class Shown(val nanos: Long, val camera: DoubleArray, val shown: DoubleArray, val applied: Double, val known: Boolean)
    val shown = ArrayList<Shown>()
    val notes = ArrayList<String>()

    init {
        GZIPInputStream(file.inputStream()).bufferedReader().forEachLine { l ->
            val p = l.split(" ")
            when (p[0]) {
                "G" -> gyro.add(p[1].toLong(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "F" -> views += FrameView(p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4].toDouble(), p[5].toDouble(), p[6].toDouble(), p[7].toFloat(), p[8], p[9].toBoolean())
                "P" -> shown += Shown(p[1].toLong(), DoubleArray(3) { p[2 + it].toDouble() }, DoubleArray(3) { p[5 + it].toDouble() }, p[8].toDouble(), p[9].toBoolean())
                else -> notes += l
            }
        }
    }
}

/**
 * [csv] is motion.py's output for the recorded video. What the video still shows plus the correction
 * drawn is what the camera did; the gyro shifted in time and scaled that explains it best gives the
 * clock offset and the focal length error to put into the app.
 */
fun clip(data: File, csv: File?) {
    val c = Clip(data)
    c.notes.forEach(::println)
    val byTime = c.views.associateBy { it.startNanos }
    val known = c.shown.filter { byTime[it.nanos] != null }
    println("${c.shown.size} frames drawn, ${known.size} with camera data, ${c.shown.count { !it.known }} without motion data, ${c.shown.count { it.applied < 1 }} held back")
    if (known.size < 30) return
    val v = known.map { byTime.getValue(it.nanos) }
    println("exposure %.1f-%.1f ms, skew %.1f ms, zoom %.2f-%.2f, focal %.0f-%.0f px, lens %s, lens still %s".format(
        v.minOf { it.exposureNanos } / 1e6, v.maxOf { it.exposureNanos } / 1e6, v[0].skewNanos / 1e6, v.minOf { it.zoom }, v.maxOf { it.zoom },
        v.minOf { it.focalPx }, v.maxOf { it.focalPx }, v.map { it.lens }.distinct(), v.map { it.lensStill }.distinct()))
    val focal = v[v.size / 2].focalPx
    for ((name, a) in listOf("right/left" to 1, "up/down" to 0)) {
        val limit = 0.05 * 1920 / focal
        val camera = known.map { it.camera[a] }.toDoubleArray()
        println("$name camera  ${PanSimulation.score(listOf(PanSimulation.motion(camera, focal)))}")
        println("$name planned ${PanSimulation.score(listOf(PanSimulation.motion(known.map { it.shown[a] }.toDoubleArray(), focal / (1 - PanStabilizer.CROP))))}")
        println("$name current code ${PanSimulation.score(listOf(PanSimulation.motion(PanSimulation.plan(camera, limit, PanStabilizer.LOOK_AHEAD), focal / (1 - PanStabilizer.CROP))))}")
    }
    if (csv == null) return
    // Picture down/right in terms of device axes: fitted, since the video may be upright or not.
    val rows = csv.readLines().drop(1).map { it.split(",") }
    val motion = rows.map { it[2].toDoubleOrNull() to it[3].toDoubleOrNull() }
    val times = rows.map { it[1].toDouble() }
    // The recorder drops frames before its start and after its stop: line the two up by their times.
    val nanos = c.shown.map { it.nanos }
    fun match(start: Int) = times.map { t ->
        val at = nanos[start] + ((t - times[0]) * 1e9).toLong()
        val i = nanos.binarySearch(at).let { if (it >= 0) it else -it - 1 }
        listOf(i - 1, i).filter { it in nanos.indices }.minBy { kotlin.math.abs(nanos[it] - at) }
    }
    fun miss(start: Int, m: List<Int>) = m.indices.maxOf { kotlin.math.abs(nanos[m[it]] - nanos[start] - (times[it] - times[0]) * 1e9) } / 1e6
    val start = nanos.indices.minBy { miss(it, match(it)) }
    val frames = match(start)
    println("Video frame 0 is drawn frame $start; times agree within %.1f ms".format(miss(start, frames)))
    if (miss(start, frames) > 10) { println("Not the same clip?"); return }
    var best = Triple(Double.MAX_VALUE, 0.0, 0.0)
    val r0 = DoubleArray(3); val r1 = DoubleArray(3)
    for (tenth in -400..400) {
        val shift = tenth * 100_000L
        var gg = 0.0; var gm = 0.0; var mm = 0.0; var n = 0
        for (k in 1 until motion.size) {
            val s1 = c.shown[frames[k]]; val s0 = c.shown[frames[k - 1]]
            val v1 = byTime[s1.nanos] ?: continue; val v0 = byTime[s0.nanos] ?: continue
            val dx = motion[k].first?.takeIf { it.isFinite() } ?: continue
            val dy = motion[k].second?.takeIf { it.isFinite() } ?: continue
            c.gyro.rotationAt(v1.middleNanos + shift, r1); c.gyro.rotationAt(v0.middleNanos + shift, r0)
            val out = v1.focalPx / (1 - PanStabilizer.CROP)
            val m = doubleArrayOf(
                -dx / out - ((s1.shown[1] - s1.camera[1]) - (s0.shown[1] - s0.camera[1])),
                dy / out - ((s1.shown[0] - s1.camera[0]) - (s0.shown[0] - s0.camera[0])),
            )
            // Device axes to picture axes, from the drawn data itself.
            val g = axes(c, r0, r1)
            for (i in 0..1) { gg += g[i] * g[i]; gm += g[i] * m[i]; mm += m[i] * m[i]; n++ }
        }
        if (n == 0 || gg == 0.0) continue
        val scale = gm / gg
        val left = sqrt((mm - scale * gm).coerceAtLeast(0.0) / n) * focal
        if (left < best.first) best = Triple(left, tenth / 10.0, scale)
    }
    println("Gyro against the video: best at %.1f ms, focal length x%.3f, %.2f px per frame unexplained".format(best.second, best.third, best.first))
}

private var map: IntArray? = null

/** Yaw and pitch of the picture from two device rotations; the axis assignment is read off the first frames. */
private fun axes(c: Clip, r0: DoubleArray, r1: DoubleArray): DoubleArray {
    val d = DoubleArray(3) { r1[it] - r0[it] }
    val m = map ?: run {
        val times = c.views.associateBy { it.startNanos }
        val pairs = c.shown.filter { it.known && times[it.nanos] != null }.zipWithNext().take(200)
        val a = DoubleArray(3); val b = DoubleArray(3)
        val corr = Array(2) { DoubleArray(2) }
        for ((p, q) in pairs) {
            c.gyro.rotationAt(times.getValue(p.nanos).middleNanos, a); c.gyro.rotationAt(times.getValue(q.nanos).middleNanos, b)
            for (i in 0..1) for (j in 0..1) corr[i][j] += (q.camera[i] - p.camera[i]) * (b[j] - a[j])
        }
        // corr[i][j]: picture axis i (0 = right, 1 = down) against device axis j.
        IntArray(2) { i -> (if (kotlin.math.abs(corr[i][0]) > kotlin.math.abs(corr[i][1])) 1 else 2) * (if (corr[i][if (kotlin.math.abs(corr[i][0]) > kotlin.math.abs(corr[i][1])) 0 else 1] < 0) -1 else 1) }
            .also { map = it }
    }
    fun pick(k: Int) = (if (k < 0) -1 else 1) * d[kotlin.math.abs(k) - 1]
    return doubleArrayOf(pick(m[1]), pick(m[0]))
}
