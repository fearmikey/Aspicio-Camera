package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs
import kotlin.math.exp

/**
 * Steadies the viewfinder a little while the app's own stabilizer records: the recorded video is steadied
 * with half a second of look-ahead ([PanStabilizer]), which a live picture can't wait for. This one only
 * takes the quick shake out and lets go of everything slower, so the viewfinder still follows the hand.
 *
 * Each frame is moved by the difference between where the camera pointed and a smoothed version of it, inside
 * the margin the recording's crop leaves around the viewfinder anyway: nothing more is cropped. The farther
 * off, the faster it catches up, so a pan isn't held back and then let go.
 *
 * [show] belongs to one thread (main); [view] may come from the camera's.
 */
class ViewfinderSteadier(private val gyro: GyroTrack, private val tuning: Tuning = Tuning()) {
    data class Tuning(
        /** How long the picture takes to follow a small movement, seconds: shake quicker than this is taken out. */
        val followSeconds: Double = 0.25,
        /** Share of the margin it may use. */
        val marginShare: Double = 0.6,
        /** How much faster it follows at the edge of that share. */
        val edgeHaste: Double = 4.0,
    )

    /** How far to move the picture right and down, as shares of its long side. */
    class Shift(var right: Double = 0.0, var down: Double = 0.0)

    private val device = DoubleArray(3)
    private val offset = DoubleArray(2)
    private val last = DoubleArray(2)
    private var lastNanos = 0L

    @Volatile private var latest: Seen? = null

    private class Seen(val view: FrameView, val focal: Double)

    // When the camera's last frames began, to tell which one comes next.
    private val starts = LongArray(16)
    private var started = 0

    /** What the camera reports about a frame of a stream [longSide] pixels long. Any thread. */
    fun view(view: FrameView, longSide: Int) {
        if (longSide <= 0) return
        latest = Seen(view, view.focalPx / longSide)
        synchronized(starts) { starts[started++ % starts.size] = view.startNanos }
    }

    /**
     * The stamp of the frame that follows the one stamped [nanos]: the next the camera reported, or one usual
     * gap later when its report isn't in yet.
     */
    fun after(nanos: Long): Long = synchronized(starts) {
        val known = starts.take(minOf(started, starts.size)).sorted()
        known.firstOrNull { it > nanos + SAME_NS }?.let { return it }
        val gaps = known.zipWithNext { a, b -> b - a }.sorted()
        nanos + (gaps.getOrNull(gaps.size / 2) ?: PanStabilizer.FRAME_NS.toLong())
    }

    fun reset() {
        offset.fill(0.0)
        lastNanos = 0L
    }

    /**
     * The shift for the viewfinder frame stamped [nanos]. [roomRight] and [roomDown]: how far the picture can
     * move each way before its border shows, as shares of its long side. Without motion data the picture glides
     * back to the middle.
     */
    fun show(nanos: Long, roomRight: Double, roomDown: Double, out: Shift) {
        val seen = latest
        val dt = (nanos - lastNanos) / 1e9
        // The same frame again, or one guessed a little too late: it stays where it is.
        val again = lastNanos != 0L && dt <= 0 && dt > -MAX_GAP_S
        val middle = seen?.let { nanos + it.view.middleNanos - it.view.startNanos } ?: nanos
        val known = gyro.rotationAt(middle, device) && seen != null && seen.view.lensStill && seen.focal > 0 &&
            abs(nanos - seen.view.startNanos) < STALE_NS
        // Held upright the picture's right is the phone's, and its down the phone's -y.
        val turnUp = device[0]
        val turnRight = -device[1]
        if (again) {
            place(seen, roomRight, roomDown, out)
            return
        }
        if (lastNanos == 0L || dt <= 0 || dt > MAX_GAP_S) {
            offset.fill(0.0)
        } else {
            val focal = seen?.focal ?: 0.0
            follow(0, if (known) turnRight - last[0] else 0.0, focal, roomRight, dt)
            follow(1, if (known) turnUp - last[1] else 0.0, focal, roomDown, dt)
        }
        last[0] = turnRight
        last[1] = turnUp
        lastNanos = nanos
        place(seen, roomRight, roomDown, out)
    }

    /** Turned right, what it sees moves left: the picture goes right. Turned up, it moves down: up. */
    private fun place(seen: Seen?, roomRight: Double, roomDown: Double, out: Shift) {
        val focal = seen?.focal ?: 0.0
        out.right = (offset[0] * focal).coerceIn(-roomRight, roomRight)
        out.down = (-offset[1] * focal).coerceIn(-roomDown, roomDown)
    }

    private fun follow(axis: Int, turned: Double, focal: Double, room: Double, dt: Double) {
        val limit = if (focal > 0) room * tuning.marginShare / focal else 0.0
        if (limit <= 0) {
            offset[axis] = 0.0
            return
        }
        val off = offset[axis] + turned
        val far = (abs(off) / limit).coerceAtMost(1.0)
        val rate = (1 + tuning.edgeHaste * far * far) / tuning.followSeconds
        offset[axis] = (off * exp(-rate * dt)).coerceIn(-limit, limit)
    }

    private companion object {
        /** A pause longer than this starts over. */
        const val MAX_GAP_S = 0.25
        /** Camera data older than this says nothing about the frame on screen. */
        const val STALE_NS = 500_000_000L
        const val SAME_NS = 1_000_000L
    }
}
