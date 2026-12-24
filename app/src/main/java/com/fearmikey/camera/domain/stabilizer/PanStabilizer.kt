package com.fearmikey.camera.domain.stabilizer

import java.util.TreeMap
import kotlin.math.abs

/**
 * The stabilizer's decisions for one recording, without any Android types: frames go in with
 * their timestamps, come out [lookAhead] frames later with a [WarpGrid] to draw them with.
 *
 * Frames and [draw] belong to one thread (GL); [addView] may come from the camera's.
 */
class PanStabilizer(
    private val gyro: GyroTrack,
    private val lookAhead: Int = LOOK_AHEAD,
    private val crop: Double = CROP,
) {
    /** One stored frame. [slot] is the caller's (which texture holds it). */
    private class Pending(val slot: Int, val nanos: Long) {
        var view: FrameView? = null
        val angle = DoubleArray(3)
        var known = false
    }

    /** What was drawn, for the log and the debug recording. Angles: picture right, down, forward. */
    class Drawn(
        val slot: Int, val nanos: Long, val view: FrameView?, val camera: DoubleArray, val shown: DoubleArray,
        /** Share of the planned correction drawn (below 1: the border guard stepped in). */
        val applied: Double,
        /** The camera's data and the gyro covered this frame. */
        val known: Boolean,
        /** Share of the correction allowed: below 1 while easing out or in. */
        val hold: Double,
    )

    private val pending = ArrayDeque<Pending>()
    private val views = TreeMap<Long, FrameView>()
    private val planners = Array(3) { PathPlanner() }
    private var lastView: FrameView? = null
    private var lastNanos = 0L
    private val lastLimit = DoubleArray(3)
    private var axes: PictureAxes? = null
    private var grid: WarpGrid? = null
    private val device = DoubleArray(3)

    val warp: WarpGrid get() = grid!!
    val stored: Int get() = pending.size

    // How much of the correction is allowed goes from one share to another over EASE_NS of video.
    private var fadeFrom = 1.0
    private var fadeTo = 1.0
    private var fadeSince = 0L
    private var lastHold = 1.0

    /** Eases the correction out: from [eased] on, frames are the plain center crop. */
    fun letGo() = fade(0.0)

    /** After frames that went straight through: stabilizes again, easing the correction in. */
    fun takeHold() {
        planners.forEach { it.reset() }
        lastLimit.fill(0.0)
        lastNanos = 0L
        lastHold = 0.0
        eased = false
        fade(1.0)
    }

    private fun fade(to: Double) {
        fadeFrom = lastHold
        fadeTo = to
        fadeSince = 0L
    }

    /** The correction is gone, down to the last drawn frame. */
    var eased = false
        private set

    /**
     * Share of the correction allowed at [nanos]: by time, not by frame, since a phone that can't
     * keep up draws fewer of them. The path planner sees it coming in the look-ahead.
     */
    private fun hold(nanos: Long): Double {
        if (fadeFrom == fadeTo) return fadeTo
        val x = ((nanos - fadeSince).toDouble() / EASE_NS).coerceIn(0.0, 1.0)
        return fadeFrom + (fadeTo - fadeFrom) * x * x * (3 - 2 * x)
    }

    /** Leaves the oldest frame out; returns its slot. */
    fun drop(): Int = pending.removeFirst().slot

    /** Starts over (a new recording, or after a pause): nothing before it matters. */
    fun reset() {
        pending.clear()
        fadeFrom = 1.0
        fadeTo = 1.0
        lastHold = 1.0
        eased = false
        planners.forEach { it.reset() }
        lastLimit.fill(0.0)
        lastNanos = 0L
        lastView = null
    }

    /** The finished video's size and how it sits on the phone. */
    fun configure(width: Int, height: Int, axes: PictureAxes) {
        if (grid?.width != width || grid?.height != height) grid = WarpGrid(width, height, crop)
        this.axes = axes
    }

    /** What the camera reports about the frame exposed from [FrameView.startNanos]. Any thread. */
    fun addView(view: FrameView) = synchronized(views) {
        views[view.startNanos] = view
        while (views.size > MAX_VIEWS) views.pollFirstEntry()
    }

    /** A new frame, stamped [nanos] in the gyro's clock, is stored in [slot]. */
    fun addFrame(slot: Int, nanos: Long) {
        pending.addLast(Pending(slot, nanos))
    }

    /**
     * A frame is due: enough frames after it are known, or no more are waited for ([flush]). Never
     * more than [MAX_WAIT_NS], however slowly frames come: CameraX's recorder gives late video one
     * second when it stops, and keeps under four seconds of sound waiting for the first frame.
     */
    fun due(flush: Boolean): Boolean = when {
        pending.isEmpty() -> false
        flush || pending.size > lookAhead -> true
        else -> pending.last().nanos - pending.first().nanos >= MAX_WAIT_NS
    }

    /** Plans the oldest frame and fills [warp] for it. Call only when [due]. */
    fun draw(): Drawn {
        val axes = axes!!
        val grid = grid!!
        val n = pending.size
        for (p in pending) locate(p, axes)
        val frame = pending.first()
        val view = frame.view ?: lastView ?: FrameView(frame.nanos, 0, 0, DEFAULT_FOCAL * maxOf(grid.width, grid.height))
        val step = DoubleArray(n) { i ->
            val before = if (i == 0) lastNanos else pending[i - 1].nanos
            if (before == 0L) 1.0 else (pending[i].nanos - before) / FRAME_NS
        }
        if (fadeSince == 0L) fadeSince = frame.nanos
        val hold = hold(frame.nanos)
        lastHold = hold
        eased = hold == 0.0 && fadeTo == 0.0
        val shown = DoubleArray(3)
        var rollOff = 0.0
        for (axis in intArrayOf(2, 1, 0)) {
            // The crop's room for each frame, at that frame's own zoom.
            val room = DoubleArray(n) { i ->
                val share = hold(pending[i].nanos)
                val focal = (pending[i].view ?: view).focalPx
                // A turned picture needs some of the sideways and up/down room for its corners.
                when (axis) {
                    2 -> ROLL_LIMIT * minOf(1.0, grid.marginY / ROLL_SHARE / (ROLL_LIMIT * grid.width / 2), grid.marginX / ROLL_SHARE / (ROLL_LIMIT * grid.height / 2)) * share
                    1 -> (grid.marginX - rollOff * grid.height / 2 - SHUTTER_ROOM * grid.marginX).coerceAtLeast(0.0) / focal * share
                    else -> (grid.marginY - rollOff * grid.width / 2 - SHUTTER_ROOM * grid.marginY).coerceAtLeast(0.0) / focal * share
                }
            }
            val limits = DoubleArray(n) { if (pending[it].known) room[it] else 0.0 }
            // Data lost from one frame to the next: let go of the correction gradually. Never beyond
            // the room there is, which shrinks 20 times from 0.5x to 10x.
            limits[0] = maxOf(limits[0], minOf(lastLimit[axis] * LET_GO, room[0]))
            lastLimit[axis] = limits[0]
            shown[axis] = planners[axis].next(DoubleArray(n) { pending[it].angle[axis] }, limits, step)
            if (axis == 2) rollOff = abs(shown[2] - frame.angle[2])
        }
        val base = frame.angle
        val row = DoubleArray(3)
        val applied = grid.fill(view.focalPx, axes.readoutRight, axes.readoutDown) { share, out ->
            if (frame.known && gyro.rotationAt(view.rowNanos(share), device)) axes.toPicture(device, row) else base.copyInto(row)
            for (k in 0..2) out[k] = shown[k] - base[k] - (row[k] - base[k]) * hold
        }
        pending.removeFirst()
        lastNanos = frame.nanos
        lastView = view
        return Drawn(frame.slot, frame.nanos, frame.view, base.copyOf(), shown, applied, frame.known, hold)
    }

    /** The oldest frame as the plain center crop: the way out when [draw] failed on it. */
    fun drawPlain(): Drawn {
        val frame = pending.removeFirst()
        grid!!.fill(1000.0, 0, 1) { _, out -> out.fill(0.0) }
        planners.forEach { it.reset() }
        lastNanos = frame.nanos
        return Drawn(frame.slot, frame.nanos, frame.view, frame.angle, frame.angle, 0.0, known = false, hold = lastHold)
    }

    private fun locate(p: Pending, axes: PictureAxes) {
        if (p.view?.estimated != false) p.view = synchronized(views) { viewOf(p.nanos) }
        val view = p.view
        // Without the camera's word on this frame: the usual exposure is close enough to follow it.
        val nanos = view?.middleNanos ?: (p.nanos + (lastView?.let { it.middleNanos - it.startNanos } ?: 0L))
        val covered = gyro.rotationAt(nanos, device)
        axes.toPicture(device, p.angle)
        p.known = covered && (view ?: lastView)?.lensStill == true
    }

    /**
     * The result of the frame shot at [nanos]. SurfaceTexture and CaptureResult give the same time (a
     * few microseconds are let through). While it is missing the closest frame's stands in: lens and
     * zoom may have changed completely since the last one that matched.
     */
    private fun viewOf(nanos: Long): FrameView? {
        val before = views.floorEntry(nanos)?.value
        val after = views.ceilingEntry(nanos)?.value
        val closest = listOfNotNull(before, after).minByOrNull { abs(it.startNanos - nanos) } ?: return null
        val off = abs(closest.startNanos - nanos)
        return when {
            off < MATCH_NS -> closest
            off < NEIGHBOR_NS -> closest.copy(startNanos = nanos, estimated = true)
            else -> null
        }
    }

    companion object {
        /** Half a second at 30 fps: every stored frame costs 8 MB at 1080p. */
        const val LOOK_AHEAD = 15

        /** Share of the frame's width and height given up for the correction. */
        const val CROP = 0.12

        const val FRAME_NS = 1e9 / 30
        const val MAX_WAIT_NS = 550_000_000L
        private const val MATCH_NS = 1_000_000L
        private const val NEIGHBOR_NS = 500_000_000L
        private const val MAX_VIEWS = 90

        /** Largest turn taken out, radians (1 degree), and the share of the margin it may take (1/2). */
        private const val ROLL_LIMIT = 0.01745
        private const val ROLL_SHARE = 2.0

        /** Margin kept for rows exposed before and after the middle one. */
        private const val SHUTTER_ROOM = 0.05
        private const val LET_GO = 0.85
        const val EASE_NS = 1_200_000_000L

        /** Pixels per radian over the long side of a 1x main camera, until the camera says better. */
        private const val DEFAULT_FOCAL = 0.7
    }
}
