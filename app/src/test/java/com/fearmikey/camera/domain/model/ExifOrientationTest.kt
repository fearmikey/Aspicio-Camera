package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ExifOrientationTest {

    /** Where the stored pixel (x, y) of a w x h picture shows, per the EXIF specification. */
    private fun shown(orientation: Int, x: Int, y: Int, w: Int, h: Int): Pair<Int, Int> = when (orientation) {
        1 -> x to y
        2 -> w - 1 - x to y
        3 -> w - 1 - x to h - 1 - y
        4 -> x to h - 1 - y
        5 -> y to x
        6 -> h - 1 - y to x
        7 -> h - 1 - y to w - 1 - x
        8 -> y to w - 1 - x
        else -> error("no such orientation")
    }

    @Test
    fun turnsClockwiseThenMirrors() {
        val (w, h) = 4 to 3
        for (degrees in listOf(0, 90, 180, 270, 360, -90)) for (mirrored in listOf(false, true)) {
            for (x in 0 until w) for (y in 0 until h) {
                var p = x to y
                var size = w to h
                repeat(Math.floorMod(degrees, 360) / 90) {
                    p = size.second - 1 - p.second to p.first
                    size = size.second to size.first
                }
                if (mirrored) p = size.first - 1 - p.first to p.second
                assertEquals("$degrees $mirrored", p, shown(exifOrientation(degrees, mirrored), x, y, w, h))
            }
        }
    }
}
