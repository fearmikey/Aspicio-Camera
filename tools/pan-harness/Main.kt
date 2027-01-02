package com.fearmikey.camera.domain.stabilizer

import java.io.File
import kotlin.random.Random

private const val W = 1920.0
private val ALL_ERRORS = PanSimulation.Errors(gyroNoise = 0.015, biasDegS = 0.1, latencyMs = 5.0, focalScale = 0.95, ois = 0.05, lensPlayPx = 0.6)

private class Setup(
    val lookAhead: Int = 15, val crop: Double = 0.12, val tuning: PathPlanner.Tuning = PathPlanner.Tuning(),
    val frame: Double = W, val zoom: Double = 10.0,
)

private fun run(pan: PanSimulation.Pan, shake: PanSimulation.Shake, errors: PanSimulation.Errors, s: Setup, runs: Int = 12, stabilize: Boolean = true): Pair<PanSimulation.Score, Double> {
    val focal = PanSimulation.FOCAL_10X * s.zoom / 10
    val limit = s.crop / 2 * s.frame / focal
    var used = 0.0
    val m = List(runs) {
        val a = PanSimulation.axis(10.0, pan, shake, errors, focal, Random(100 + it))
        if (!stabilize) PanSimulation.motion(a.picture, focal) else {
            val p = PanSimulation.plan(a.gyro, limit, s.lookAhead, s.tuning)
            used = maxOf(used, PanSimulation.used(a.gyro, p, limit))
            PanSimulation.motion(PanSimulation.shown(a, p, errors.focalScale), focal / (1 - s.crop))
        }
    }
    return PanSimulation.score(m) to used
}

private fun row(name: String, r: Pair<PanSimulation.Score, Double>) =
    println("| %-44s | %5.2f | %5.2f | %5.2f | %5.1f | %3.0f%% |".format(name, r.first.jitter, r.first.p90, r.first.jumpsPerSecond, r.first.biggestJump, r.second * 100))

private fun head(title: String) {
    println("\n### $title\n\n| case | jitter px | p90 | jumps >12 px /s | biggest | margin used |\n|---|---|---|---|---|---|")
}

fun main(args: Array<String>) {
    val shake = PanSimulation.Shake()
    val err = PanSimulation.Errors()
    if (args.firstOrNull() == "tune") {
        for (sm in listOf(8.0, 12.0, 16.0, 22.0, 30.0)) for (sp in listOf(0.0, 0.004, 0.02)) for (ew in listOf(0.0, 60.0, 1000.0)) {
            val t = PathPlanner.Tuning(smoothingFrames = sm, speedCost = sp, endWeight = ew)
            head("smooth $sm speed $sp end $ew")
            for (v in listOf(0.0, 12.0, 21.0, 40.0)) row("$v", run(PanSimulation.steady(v), shake, err, Setup(tuning = t)))
            row("portrait 21", run(PanSimulation.steady(21.0), shake, err, Setup(tuning = t, frame = 1080.0)))
            row("hold-pan-hold", run(PanSimulation.holdPanHold(30.0), shake, err, Setup(tuning = t)))
        }
        return
    }
    if (args.firstOrNull() == "trip") return trip()
    if (args.firstOrNull() == "viewfinder") return viewfinder(args.drop(1).map(::File))
    if (args.firstOrNull() == "guidedsim") return guidedSim(File(args[1]))
    if (args.firstOrNull() == "guided") return guidedSessions(args.getOrNull(1)?.toInt() ?: 60)
    if (args.firstOrNull() == "delayhand") return delayHand(args.drop(1))
    if (args.firstOrNull() == "delaysim") return delaySim(File(args[1]))
    if (args.firstOrNull() == "delay") return delay(args.drop(1))
    if (args.firstOrNull() == "choice") return choice(File(args[1]))
    if (args.firstOrNull() == "shake") return shake(args.getOrNull(1)?.let(::File))
    if (args.firstOrNull() == "clip") return clip(File(args[1]), args.getOrNull(2)?.let(::File))
    if (args.firstOrNull() == "export") {
        val e = err.copy(latencyMs = 4.0, focalScale = 0.97)
        val a = PanSimulation.axis(10.0, PanSimulation.steady(21.0), shake, e, PanSimulation.FOCAL_10X, Random(100))
        val p = PanSimulation.plan(a.gyro, 0.06 * W / PanSimulation.FOCAL_10X, 15)
        val left = PanSimulation.motion(PanSimulation.shown(a, p, e.focalScale), PanSimulation.FOCAL_10X / 0.88)
        println("raw ${PanSimulation.score(listOf(PanSimulation.motion(a.picture, PanSimulation.FOCAL_10X)))}\nstabilized ${PanSimulation.score(listOf(left))}")
        File(args[1]).writeText("picture,gyro,planned,focal\n" + p.indices.joinToString("\n") { "${a.picture[it]},${a.gyro[it]},${p[it]},${e.focalScale}" })
        return
    }
    val speeds = listOf(0.0 to "hold", 12.0 to "pan 12 px/frame", 21.0 to "pan 21 px/frame", 40.0 to "pan 40 px/frame")
    head("10x, no stabilization")
    for ((v, n) in speeds) row(n, run(PanSimulation.steady(v), shake, err, Setup(), stabilize = false))
    head("10x, causal (no look-ahead)")
    for ((v, n) in speeds) row(n, run(PanSimulation.steady(v), shake, err, Setup(lookAhead = 0)))
    head("10x, 15 frames of look-ahead")
    for ((v, n) in speeds) row(n, run(PanSimulation.steady(v), shake, err, Setup()))
    row("hold, pan 30, hold", run(PanSimulation.holdPanHold(30.0), shake, err, Setup()))
    row("pan 21, phone upright (1080 wide)", run(PanSimulation.steady(21.0), shake, err, Setup(frame = 1080.0)))
    println("\nHold: rms drift, px per frame (camera itself / stabilized), by cost of speed")
    for (sp in listOf(0.0, 0.002, 0.004, 0.02)) {
        val focal = PanSimulation.FOCAL_10X; val limit = 0.06 * W / focal
        var raw = 0.0; var out = 0.0; var n = 0
        repeat(12) {
            val a = PanSimulation.axis(10.0, PanSimulation.hold, shake, err, focal, Random(100 + it))
            val p = PanSimulation.plan(a.gyro, limit, 15, PathPlanner.Tuning(speedCost = sp))
            PanSimulation.motion(a.picture, focal).forEach { v -> raw += v * v }
            PanSimulation.motion(PanSimulation.shown(a, p, 1.0), focal / 0.88).forEach { v -> out += v * v; n++ }
        }
        println("  $sp: %.2f / %.2f".format(kotlin.math.sqrt(raw / n), kotlin.math.sqrt(out / n)))
    }
    head("Look-ahead (pan 21 px/frame)")
    for (n in listOf(0, 5, 10, 15, 20, 30)) row("$n frames", run(PanSimulation.steady(21.0), shake, err, Setup(lookAhead = n)))
    for (n in listOf(15, 10, 8, 5)) {
        head("$n frames of look-ahead (${(n + 2) * 1920 * 1080 * 4 / 1_000_000} MB), nominal and every error source at once")
        for ((v, name) in speeds) row(name, run(PanSimulation.steady(v), shake, err, Setup(lookAhead = n)))
        for ((v, name) in speeds) row("all errors, $name", run(PanSimulation.steady(v), shake, ALL_ERRORS, Setup(lookAhead = n)))
        row("hold, pan 30, hold", run(PanSimulation.holdPanHold(30.0), shake, err, Setup(lookAhead = n)))
        row("pan 21, phone upright, shaky (2.4 deg/s)", run(PanSimulation.steady(21.0), shake.copy(tremorDegS = 2.4), err, Setup(lookAhead = n, frame = 1080.0)))
    }
    head("Crop (pan 21 px/frame)")
    for (c in listOf(0.06, 0.08, 0.10, 0.12, 0.15, 0.20)) row("${(c * 100).toInt()}%", run(PanSimulation.steady(21.0), shake, err, Setup(crop = c)))
    head("How shaky the hand is (pan 21 px/frame)")
    for (d in listOf(0.6, 1.2, 1.8, 2.4)) row("$d deg/s", run(PanSimulation.steady(21.0), shake.copy(tremorDegS = d), err, Setup()))
    row("walking (+5 deg/s steps) at 10x", run(PanSimulation.steady(21.0), shake.copy(walkDegS = 5.0), err, Setup()))
    row("walking (+5 deg/s steps) at 2x", run(PanSimulation.steady(21.0), shake.copy(walkDegS = 5.0), err, Setup(zoom = 2.0)))
    head("Error sources (pan 21 px/frame)")
    row("none", run(PanSimulation.steady(21.0), shake, PanSimulation.Errors(0.0, 0.0, 0.0, 1.0, 0.0, 0.0), Setup()))
    for (ms in listOf(1.0, 2.0, 4.0, 8.0, 15.0)) row("gyro clock off by $ms ms", run(PanSimulation.steady(21.0), shake, err.copy(latencyMs = ms), Setup()))
    for (f in listOf(0.98, 0.95, 0.90, 1.05)) row("focal length x$f", run(PanSimulation.steady(21.0), shake, err.copy(focalScale = f), Setup()))
    for (n in listOf(0.02, 0.05)) row("gyro noise $n deg/s/rtHz", run(PanSimulation.steady(21.0), shake, err.copy(gyroNoise = n), Setup()))
    for (b in listOf(0.2, 1.0)) row("gyro bias $b deg/s", run(PanSimulation.steady(21.0), shake, err.copy(biasDegS = b), Setup()))
    for (o in listOf(0.1, 0.3, 0.6, 0.9)) row("optical stab. unseen, takes out ${(o * 100).toInt()}%", run(PanSimulation.steady(21.0), shake, err.copy(ois = o), Setup()))
    val all = ALL_ERRORS
    for ((v, n) in speeds) row("all together (see README), $n", run(PanSimulation.steady(v), shake, all, Setup()))
    row("all together, phone upright, pan 21", run(PanSimulation.steady(21.0), shake, all, Setup(frame = 1080.0)))
    row("optical stab. 90% alone, no gyro", run(PanSimulation.steady(21.0), shake, err.copy(ois = 0.9), Setup(), stabilize = false))
    clips(args)
}

/** motion.py CSVs from the phone's clips replayed as if they were the hand's motion. */
private fun clips(args: Array<String>) {
    val files = args.filter { it.endsWith(".csv") }
    if (files.isEmpty()) return
    val limit = 0.12 / 2 * W
    head("Phone clips replayed as the camera's motion (horizontal)")
    for (f in files) {
        val dx = File(f).readLines().drop(1).map { it.split(",")[2].toDoubleOrNull() }.drop(1)
        val angle = DoubleArray(dx.size + 1)
        for (i in dx.indices) angle[i + 1] = angle[i] + (dx[i]?.takeIf { it.isFinite() } ?: 0.0)
        val n = File(f).nameWithoutExtension
        row("$n as recorded", PanSimulation.score(listOf(PanSimulation.motion(angle, 1.0))) to 0.0)
        for (la in listOf(0, 10, 15)) {
            val p = PanSimulation.plan(angle, limit, la)
            row("$n, look-ahead $la", PanSimulation.score(listOf(PanSimulation.motion(p, 1 / 0.88))) to PanSimulation.used(angle, p, limit))
        }
    }
}
