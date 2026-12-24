package com.fearmikey.camera.domain.stabilizer

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The picture's correction as a grid: for each grid point of the finished frame, where in the
 * camera's frame its pixels come from. Each point is turned by the correction that fits the moment
 * its sensor row was exposed, which also takes the rolling-shutter lean out of fast pans.
 */
class WarpGrid(val width: Int, val height: Int, val crop: Double) {

    /** Source coordinates (GL texture space, origin bottom left), row by row from the bottom left. */
    val source = FloatArray(POINTS * POINTS * 2)

    /** Room for the correction around the shown part, in pixels: sideways and up/down. */
    val marginX = width * crop / 2
    val marginY = height * crop / 2

    /**
     * Fills [source] for a lens with [focal] pixels per radian. [correction] gives the rotation
     * (around picture right, down, forward; radians) from the camera to the wanted view for the row
     * at a share 0..1 along the readout, which runs towards ([readoutRight], [readoutDown]).
     * Returns the share of the correction applied: below 1 when all of it would have shown a border.
     */
    fun fill(focal: Double, readoutRight: Int, readoutDown: Int, correction: (Double, DoubleArray) -> Unit): Double {
        val rows = Array(POINTS) { DoubleArray(3).also { c -> correction(it / (POINTS - 1.0), c) } }
        if (place(focal, readoutRight, readoutDown, rows, 1.0) <= 0.5) return 1.0
        // Rare: find the largest share that fits. Share 0 is the plain center crop.
        var fits = 0.0
        var over = 1.0
        repeat(12) {
            val mid = (fits + over) / 2
            if (place(focal, readoutRight, readoutDown, rows, mid) <= 0.5) fits = mid else over = mid
        }
        place(focal, readoutRight, readoutDown, rows, fits)
        return fits
    }

    /** Places every point; returns the largest distance from the center (0.5 = the frame's edge). */
    private fun place(focal: Double, readoutRight: Int, readoutDown: Int, rows: Array<DoubleArray>, share: Double): Double {
        var far = 0.0
        var o = 0
        val shown = 1 - crop
        val v = DoubleArray(3)
        for (j in 0 until POINTS) for (i in 0 until POINTS) {
            val right = i / (POINTS - 1.0) - 0.5
            val down = 0.5 - j / (POINTS - 1.0)
            val along = (0.5 + right * readoutRight + down * readoutDown) * (POINTS - 1)
            v[0] = right * shown * width / focal
            v[1] = down * shown * height / focal
            v[2] = 1.0
            rotate(rows[Math.round(along).toInt().coerceIn(0, POINTS - 1)], share, v)
            val x = v[0] / v[2] * focal / width
            val y = v[1] / v[2] * focal / height
            far = max(far, max(kotlin.math.abs(x), kotlin.math.abs(y)))
            source[o++] = (0.5 + x).toFloat()
            source[o++] = (0.5 - y).toFloat()
        }
        return far
    }

    /** Turns [v] by the rotation vector [r] x [share] (Rodrigues). */
    private fun rotate(r: DoubleArray, share: Double, v: DoubleArray) {
        val x = r[0] * share
        val y = r[1] * share
        val z = r[2] * share
        val a = sqrt(x * x + y * y + z * z)
        if (a < 1e-12) return
        val s = sin(a) / a
        val c = (1 - cos(a)) / (a * a)
        val cx = y * v[2] - z * v[1]
        val cy = z * v[0] - x * v[2]
        val cz = x * v[1] - y * v[0]
        val dx = y * cz - z * cy
        val dy = z * cx - x * cz
        val dz = x * cy - y * cx
        v[0] += s * cx + c * dx
        v[1] += s * cy + c * dy
        v[2] += s * cz + c * dz
    }

    companion object {
        /** Grid points per side. */
        const val POINTS = 13
    }
}
