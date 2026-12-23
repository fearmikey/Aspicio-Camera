package com.fearmikey.camera.domain.stabilizer

import java.io.File
import java.util.zip.GZIPInputStream

/** Gyro of a clip's test data, exact at any moment; the picture's axes for an upright phone with the usual back camera. */
class ClipGyro(lines: List<List<String>>) : GyroDelay.Rotation {
    private val g = lines.filter { it[0] == "G" }
    private val t = LongArray(g.size) { g[it][1].toLong() }
    private val rate = Array(3) { a -> DoubleArray(g.size) { g[it][2 + a].toDouble() } }
    private val sum = Array(3) { a ->
        DoubleArray(g.size).also { s -> for (i in 1 until s.size) s[i] = s[i - 1] + (rate[a][i] + rate[a][i - 1]) / 2 * (t[i] - t[i - 1]) / 1e9 }
    }

    override fun at(nanos: Long, out: DoubleArray): Boolean {
        if (nanos <= t.first() || nanos >= t.last()) return false
        val i = t.binarySearch(nanos).let { if (it >= 0) it else -it - 2 }.coerceIn(0, t.size - 2)
        val s = (nanos - t[i]) / 1e9
        val u = (nanos - t[i]).toDouble() / (t[i + 1] - t[i])
        fun v(a: Int) = sum[a][i] + rate[a][i] * s + (rate[a][i + 1] - rate[a][i]) * u * s / 2
        out[0] = v(0)
        out[1] = -v(1)
        out[2] = -v(2)
        return true
    }
}

fun clipLines(f: File) = GZIPInputStream(f.inputStream()).bufferedReader().readLines().map { it.split(" ") }

/** Steps from PictureMotion's CSV, frame times and the clip's camera data; [small]: full size over small size. */
fun clipSteps(lines: List<List<String>>, motion: File, times: File, small: Double, lens: String?, zoomed: ClosedFloatingPointRange<Double>, maxExposureMs: Double = 100.0): List<GyroDelay.Step> {
    val views = lines.filter { it[0] == "F" }.associateBy { it[1].toLong() }
    val at = times.readLines().map { it.split(" ")[1].toLong() }
    val rows = motion.readLines().drop(1).map { it.split(",") }
    fun middle(v: List<String>) = v[1].toLong() + v[2].toLong() / 2 + (v[3].toLong() * (v[5].toDouble() + v[6].toDouble() / 2)).toLong()
    return (1 until minOf(rows.size, at.size)).mapNotNull { i ->
        val a = views[at[i - 1]] ?: return@mapNotNull null
        val b = views[at[i]] ?: return@mapNotNull null
        val z = b[7].toDouble()
        if (rows[i][8] != "1" || a[7] != b[7] || a[8] != b[8] || (lens != null && b[8] != lens) || z !in zoomed) return@mapNotNull null
        if (b[2].toLong() > maxExposureMs * 1e6) return@mapNotNull null
        GyroDelay.Step(middle(a), middle(b), rows[i][1].toDouble(), rows[i][2].toDouble(), rows[i][3].toDouble(), b[4].toDouble() / small)
    }
}

/** Shows what each clip says about the gyro's delay, whole and in stretches of [length] steps (run.sh delay dir name.gz ...). */
fun delay(args: List<String>) {
    val dir = File(args[0])
    println("| clip | lens | steps | delay | gain | explained |\n|---|---|---|---|---|---|")
    for (a in args.drop(1)) {
        val (name, data) = a.split("=")
        val lines = clipLines(File(data))
        val gyro = ClipGyro(lines)
        for (lens in lines.filter { it[0] == "F" }.map { it[8] }.distinct()) {
            val steps = clipSteps(lines, File(dir, "$name.motion"), File(dir, "$name.times"), 6.0, lens, 0.4..10.1)
            fun row(what: String, s: List<GyroDelay.Step>) = println("| $name $what | $lens | ${s.size} | " + when (val o = GyroDelay.estimate(s, gyro)) {
                is GyroDelay.Outcome.Found -> "%+.2f +-%.2f ms | %.3f | %.3f |".format(o.lateMs, o.plusMinus, o.gain, o.explained)
                is GyroDelay.Outcome.Refused -> "refused: ${o.reason} ${o.detail} | | |"
            })
            row("all", steps)
            if (steps.size >= 200) for ((k, c) in steps.chunked(120).withIndex()) if (c.size >= 90) row("part ${k + 1}", c)
        }
    }
}

/** delay_sim.py's cases: how far off, and whether it refuses where it should (run.sh delaysim dir). */
fun delaySim(dir: File) {
    class Row(val error: Double?, val plusMinus: Double, val want: String, val reason: String, val against: Boolean = false)
    val groups = LinkedHashMap<String, MutableList<Row>>()
    var nanos = 0L
    for (c in File(dir, "cases.txt").readLines().map { it.split(" ") }) {
        val lines = clipLines(File(dir, "${c[0]}.gz"))
        val steps = clipSteps(lines, File(dir, "${c[0]}.motion"), File(dir, "${c[0]}.times"), 6.0, null, 0.4..60.0).take(150)
        val group = if (c[0].startsWith("offset")) c[0].substringBeforeLast("_") else c[0].substringBefore("_")
        val gyro = ClipGyro(lines)
        val begin = System.nanoTime()
        val answer = GyroDelay.estimate(steps, gyro)
        nanos += System.nanoTime() - begin
        groups.getOrPut(group) { ArrayList() } += when (val o = answer) {
            is GyroDelay.Outcome.Found -> Row(o.lateMs - c[1].toDouble(), o.plusMinus, c[2], "gain %.2f".format(o.gain))
            is GyroDelay.Outcome.Refused -> Row(null, 0.0, c[2], "${o.reason} ${o.detail}", o.speaksAgainstUs)
        }
    }
    val all = groups.values.flatten()
    if (all.size > 200) {
        for ((g, rows) in groups) {
            val e = rows.mapNotNull { it.error }.map { v -> kotlin.math.abs(v) }.sorted()
            println("$g: ${rows.size} cases, ${e.size} answered" + (if (e.isEmpty()) "" else ", error ms median %.2f, 95%% %.2f, worst %.2f; outside its own interval %d".format(
                e[e.size / 2], e[(e.size * 95 / 100).coerceAtMost(e.size - 1)], e.last(), rows.count { it.error != null && kotlin.math.abs(it.error) > it.plusMinus })))
            println("   refused: " + rows.filter { it.error == null }.groupingBy { it.reason.substringBefore(" ") }.eachCount().toString() + "; speak against us: ${rows.count { it.against }}")
        }
        println("%.0f ms per estimate here".format(nanos / 1e6 / all.size))
        return
    }
    println("| case | expected | found | errors ms | own interval | refused because |\n|---|---|---|---|---|---|")
    for ((g, rows) in groups) {
        val found = rows.filter { it.error != null }
        println("| $g | ${rows[0].want} | ${found.size} of ${rows.size} | ${found.joinToString(" ") { "%+.2f".format(it.error) }} | ${found.joinToString(" ") { "%.2f".format(it.plusMinus) }} | " +
            rows.filter { it.error == null }.groupingBy { it.reason.substringBefore(" ") }.eachCount().entries.joinToString { "${it.key} x${it.value}" } +
            (rows.firstOrNull { it.error == null }?.let { " (${it.reason.substringAfter(" ")})" } ?: "") + " |")
    }
}

/** How often a real hand gives an answer: the gyro of phone clips as the hand, watched at some zooms (run.sh delayhand x.gz ...). */
fun delayHand(files: List<String>) {
    println("| zoom | fps | windows of 5 s | answered | error ms, 95% / worst | refused |\n|---|---|---|---|---|---|")
    val clips = files.map { f -> clipLines(File(f)).let { l -> ClipGyro(l) to l.filter { it[0] == "G" }.map { it[1].toLong() } } }
    for (zoom in listOf(1.0, 2.0, 5.0)) for (fps in listOf(30.0, 20.0)) {
        val errors = ArrayList<Double>()
        val why = HashMap<String, Int>()
        val random = kotlin.random.Random(7)
        fun noise() = 0.01 * (random.nextDouble() + random.nextDouble() + random.nextDouble() - 1.5) * 2
        val late = 5_000_000L
        for ((gyro, times) in clips) {
            var at = times.first() + 100_000_000L
            val length = (150 / fps * 1e9).toLong()
            while (at + length < times.last() - 1_200_000_000L) {
                val a = DoubleArray(3)
                val b = DoubleArray(3)
                val px = 225 * zoom
                val steps = List(150) { i ->
                    val from = at + (i * 1e9 / fps).toLong()
                    val to = at + ((i + 1) * 1e9 / fps).toLong()
                    // The picture shows what the gyro stamps [late] later.
                    gyro.at(from + late, a)
                    gyro.at(to + late, b)
                    GyroDelay.Step(from, to, -(b[1] - a[1]) * px + noise(), (b[0] - a[0]) * px + noise(), -(b[2] - a[2]) + noise() / 150, px)
                }
                when (val o = GyroDelay.estimate(steps, gyro)) {
                    is GyroDelay.Outcome.Found -> errors += kotlin.math.abs(o.lateMs - 5)
                    is GyroDelay.Outcome.Refused -> why.merge(o.reason.name, 1, Int::plus)
                }
                at += length / 2
            }
        }
        errors.sort()
        println("| ${zoom}x | ${fps.toInt()} | ${errors.size + why.values.sum()} | ${errors.size} | " + (if (errors.isEmpty()) "" else "%.2f / %.2f".format(errors[errors.size * 95 / 100], errors.last())) + " | $why |")
    }
}
