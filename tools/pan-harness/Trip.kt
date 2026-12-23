package com.fearmikey.camera.domain.stabilizer

/** 10x -> 0.5x -> 10x with each thing that could go wrong on the way (run.sh trip). */
fun trip() {
    println("\n10x -> 0.5x -> 10x: what is left at 10x before and after, 8 runs each (no stabilization: about 4.5 px, 0.2 jumps/s)\n")
    println("| case | before px | after px | after p90 | after jumps/s | biggest while zooming | sent straight through | load protection |")
    println("|---|---|---|---|---|---|---|---|")
    val b = ZoomTrip.BACK
    val h = ZoomTrip.HOME
    val cases = listOf(
        "nothing wrong" to ZoomTrip.none,
        "1a stall of 0.35 s while zooming back" to ZoomTrip.stall(b + 0.9, b + 1.25),
        "1b stall of 0.6 s" to ZoomTrip.stall(b + 0.9, b + 1.5),
        "1c every 3rd frame lost for 2 s, thread idle" to ZoomTrip.lost(b, b + 2, 3),
        "1d every 3rd frame lost for 2 s, thread busy" to ZoomTrip.lost(b, b + 2, 3, 48.0),
        "1e every 4th frame lost from then on, thread idle" to ZoomTrip.lost(b, 99.0, 4),
        "1f slow for 5 s while zooming, then fine" to ZoomTrip.slow(4.5, 9.5),
        "1g slow for good" to ZoomTrip.slow(0.0, 99.0),
        "2a focal length x0.2 (stale lens id)" to ZoomTrip.focal(0.2),
        "2b focal length x0.4" to ZoomTrip.focal(0.4),
        "2c focal length x1.9 (stale crop)" to ZoomTrip.focal(1.9),
        "2d focal length x2.6 (tele optics, main sensor)" to ZoomTrip.focal(2.6),
        "2e focal length x5" to ZoomTrip.focal(5.0),
        "2f focal length x0.9" to ZoomTrip.focal(0.9),
        "2g zoom ratio two frames late" to ZoomTrip.lateZoom(0.067),
        "3a optical reported on, really off" to ZoomTrip.opticalOn(0.0),
        "3b optical reported on, really on (90%)" to ZoomTrip.opticalOn(0.9),
        "3c optical on (90%), reported off" to ZoomTrip.opticalUnseen(0.9),
        "5 results match no frame after the lens change" to ZoomTrip.unmatched,
        "6 sensor times off by 10 ms on the telephoto" to ZoomTrip.clock(10),
    )
    for ((name, fault) in cases) for (pan in listOf(0.0, 21.0)) {
        val r = List(8) { ZoomTrip(fault, it, pan).run() }
        fun mean(f: (ZoomTrip.Result) -> Double) = r.map(f).average()
        println("| %-52s | %5.2f | %5.2f | %5.2f | %5.2f | %5.1f | %3.0f%% | %s%s |".format(
            name + if (pan > 0) ", pan 21" else "", mean { it.before.jitter }, mean { it.after.jitter }, mean { it.after.p90 }, mean { it.after.jumpsPerSecond },
            mean { it.biggestZoomedJump }, 100 * mean { it.direct.toDouble() / it.frames }, r[0].phases.joinToString(" ") { "%s@%.1f".format(it.second, it.first) }, if (r[0].governor.fellBehind) " too slow" else ""))
    }
}

private fun hands(name: String, hand: (Int) -> ZoomTrip.Hand, runs: Int = 6) {
    for ((kind, trip) in listOf("held at 10x" to false, "after 10x-0.5x-10x" to true)) for ((side, w) in listOf("sideways" to 1920, "upright" to 1080)) {
        val r = List(runs) { ZoomTrip(ZoomTrip.none, it, 0.0, hand(it), w, if (w == 1920) 1080 else 1920, trip).run() }
        fun mean(f: (ZoomTrip.Result) -> Double) = r.map(f).average()
        println("| %-34s | %-18s | %-8s | %5.1f | %5.2f / %5.2f | %5.2f / %5.2f | %5.2f | %5.1f | %4.2f | %4.0f%% | %4.1f%% |".format(name, kind, side,
            mean { it.raw.jitter }, mean { it.after.jitter }, mean { it.afterY.jitter }, mean { it.after.p90 }, mean { it.afterY.p90 },
            mean { it.after.jumpsPerSecond + it.afterY.jumpsPerSecond }, r.maxOf { maxOf(it.after.biggestJump, it.afterY.biggestJump) }, mean { it.afterRoll.jitter },
            100 * r.maxOf { it.used }, 100 * mean { it.heldBack }))
    }
}

/** How strong a shake the 12% crop takes at 10x; [phone] = a clip's test data whose gyro is used as the hand (run.sh shake [x.gz]). */
fun shake(phone: java.io.File?) {
    println("\nShake at 10x, 12%% crop (sideways / up-down)\n".format())
    println("| hand | zoom | phone | raw px | jitter px | p90 | jumps/s | biggest | roll deg | room used | held back |\n|---|---|---|---|---|---|---|---|---|---|---|")
    for (bump in listOf(0.5, 4.0)) for (d in listOf(1.2, 2.3, 3.4, 4.5))
        hands("$d deg/s rms" + if (bump > 1) ", mostly 8 Hz" else ", broad", { ZoomTrip.Tremor(it, d, bump) })
    if (phone == null) return
    val g = readGyro(phone)
    for (k in listOf(1.0, 1.5, 2.0, 3.0)) hands("owner's gyro x$k", { ZoomTrip.Recorded(g.first, g.second, k) }, 1)
    println("\nOwner's gyro at 10x upright, errors (sideways / up-down)\n\n| error | jitter px | p90 | jumps/s |\n|---|---|---|---|")
    fun row(name: String, late: Double, focal: Double) {
        val r = ZoomTrip(ZoomTrip.none, 1, 0.0, ZoomTrip.Recorded(g.first, g.second), 1080, 1920, false, late, focal).run()
        println("| %-28s | %5.2f / %5.2f | %5.2f / %5.2f | %4.2f |".format(name, r.after.jitter, r.afterY.jitter, r.after.p90, r.afterY.p90, r.after.jumpsPerSecond + r.afterY.jumpsPerSecond))
    }
    for (ms in listOf(0.0, 1.0, 2.6, 5.0, 10.0, -2.6)) row("gyro late by $ms ms", ms, 1.0)
    for (f in listOf(0.98, 0.95, 0.9, 1.05)) row("focal length x$f", 0.0, f)
}

/** Seconds and rates around the picture's axes (upright phone), without the last second: he lowers the phone there. */
private fun readGyro(file: java.io.File): Pair<DoubleArray, Array<DoubleArray>> {
    val rows = java.util.zip.GZIPInputStream(file.inputStream()).bufferedReader().readLines().filter { it.startsWith("G ") }.map { it.split(" ") }
    val t0 = rows[0][1].toLong()
    val kept = rows.filter { it[1].toLong() < rows.last()[1].toLong() - 1_200_000_000L }
    return DoubleArray(kept.size) { (kept[it][1].toLong() - t0) / 1e9 } to
        arrayOf(DoubleArray(kept.size) { kept[it][2].toDouble() }, DoubleArray(kept.size) { -kept[it][3].toDouble() }, DoubleArray(kept.size) { -kept[it][4].toDouble() })
}

/**
 * For choosing between this stabilizer and the phone's (run.sh choice x.gz): what an unknown gyro offset leaves at
 * several zooms, and walking at wide zooms.
 */
fun choice(phone: java.io.File) {
    val g = readGyro(phone)
    println("\nUnmeasured gyro offset, upright: median jitter sideways / up-down px per frame, jumps/s\n\n| hand | zoom | 0 ms | 2.6 ms | 5 ms | 10 ms | 20 ms | -10 ms |\n|---|---|---|---|---|---|---|---|")
    val hands = listOf<Pair<String, (Int) -> ZoomTrip.Hand>>(
        "owner's gyro" to { ZoomTrip.Recorded(g.first, g.second) },
        "4.5 deg/s, mostly 8 Hz" to { ZoomTrip.Tremor(it, 4.5, 4.0) },
    )
    for ((name, hand) in hands) for (zoom in listOf(1.0, 2.0, 5.0, 10.0)) {
        val cells = listOf(0.0, 2.6, 5.0, 10.0, 20.0, -10.0).map { ms ->
            val r = List(3) { ZoomTrip(ZoomTrip.none, it, 0.0, hand(it), 1080, 1920, false, ms, 1.0, zoom).run() }
            "%.2f / %.2f, %.2f".format(r.map { it.after.jitter }.average(), r.map { it.afterY.jitter }.average(), r.map { it.after.jumpsPerSecond + it.afterY.jumpsPerSecond }.average())
        }
        println("| $name | ${zoom}x | ${cells.joinToString(" | ")} |")
    }
    println("\nWalking (one axis, 2.6 ms measured and corrected)\n\n| zoom | steps deg/s | not stabilized px | stabilized px | p90 | jumps/s |\n|---|---|---|---|---|---|")
    for (zoom in listOf(0.5, 1.0, 2.0, 5.0)) for (walk in listOf(5.0, 15.0)) {
        val focal = PanSimulation.FOCAL_10X * zoom / 10
        val limit = PanStabilizer.CROP / 2 * 1080 / focal
        val shake = PanSimulation.Shake(tremorDegS = 2.0, walkDegS = walk)
        val runs = List(6) { PanSimulation.axis(8.0, PanSimulation.hold, shake, PanSimulation.Errors(), focal, kotlin.random.Random(it)) }
        val raw = PanSimulation.score(runs.map { PanSimulation.motion(it.picture, focal) })
        val out = PanSimulation.score(runs.map { PanSimulation.motion(PanSimulation.shown(it, PanSimulation.plan(it.gyro, limit, PanStabilizer.LOOK_AHEAD), 1.0), focal / (1 - PanStabilizer.CROP)) })
        println("| ${zoom}x | $walk | %.2f | %.2f | %.2f | %.2f |".format(raw.jitter, out.jitter, out.p90, out.jumpsPerSecond))
    }
}
