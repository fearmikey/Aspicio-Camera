package com.fearmikey.camera.domain.stabilizer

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
    )

    private val pending = ArrayDeque<Pending>()
    private val views = LinkedHashMap<Long, FrameView>()
    private val planners = Array(3) { PathPlanner() }
    private var lastView: FrameView? = null
    private var lastNanos = 0L
    private val lastLimit = DoubleArray(3)
    private var axes: PictureAxes? = null
    private var grid: WarpGrid? = null
    private val device = DoubleArray(3)

    val warp: WarpGrid get() = grid!!
    val stored: Int get() = pending.size

    private var lettingGo = false
    private var lettingGoSince = 0L

    /** Eases the correction out over [EASE_NS] of video: from [eased] on, frames are the plain center crop. */
    fun letGo() {
        lettingGo = true
    }

    /** The correction is gone, down to the last drawn frame. */
    var eased = false
        private set

    /**
     * Share of the correction allowed at [nanos]: by time, not by frame, since a phone that can't
     * keep up draws fewer of them. The path planner sees it coming in the look-ahead.
     */
    private fun hold(nanos: Long): Double {
        if (!lettingGo) return 1.0
        val x = ((nanos - lettingGoSince).toDouble() / EASE_NS).coerceIn(0.0, 1.0)
        return 1 - x * x * (3 - 2 * x)
    }

    /** Leaves the oldest frame out; returns its slot. */
    fun drop(): Int = pending.removeFirst().slot

    /** Starts over (a new recording, or after a pause): nothing before it matters. */
    fun reset() {
        pending.clear()
        lettingGo = false
        lettingGoSince = 0L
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
        while (views.size > MAX_VIEWS) views.remove(views.keys.first())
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
        if (lettingGo && lettingGoSince == 0L) lettingGoSince = frame.nanos
        val hold = hold(frame.nanos)
        eased = hold == 0.0
        val shown = DoubleArray(3)
        var rollOff = 0.0
        for (axis in intArrayOf(2, 1, 0)) {
            val limits = DoubleArray(n) { i ->
                if (!pending[i].known) return@DoubleArray 0.0
                val share = hold(pending[i].nanos)
                val focal = (pending[i].view ?: view).focalPx
                // A turned picture needs some of the sideways and up/down room for its corners.
                when (axis) {
                    2 -> ROLL_LIMIT * minOf(1.0, grid.marginY / ROLL_SHARE / (ROLL_LIMIT * grid.width / 2), grid.marginX / ROLL_SHARE / (ROLL_LIMIT * grid.height / 2)) * share
                    1 -> (grid.marginX - rollOff * grid.height / 2 - SHUTTER_ROOM * grid.marginX).coerceAtLeast(0.0) / focal * share
                    else -> (grid.marginY - rollOff * grid.width / 2 - SHUTTER_ROOM * grid.marginY).coerceAtLeast(0.0) / focal * share
                }
            }
            // Data lost from one frame to the next: let go of the correction gradually.
            limits[0] = maxOf(limits[0], lastLimit[axis] * LET_GO)
            if (eased) limits[0] = 0.0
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
        return Drawn(frame.slot, frame.nanos, frame.view, base.copyOf(), shown, applied, frame.known)
    }

    /** The oldest frame as the plain center crop: the way out when [draw] failed on it. */
    fun drawPlain(): Drawn {
        val frame = pending.removeFirst()
        grid!!.fill(1000.0, 0, 1) { _, out -> out.fill(0.0) }
        planners.forEach { it.reset() }
        lastNanos = frame.nanos
        return Drawn(frame.slot, frame.nanos, frame.view, frame.angle, frame.angle, 0.0, known = false)
    }

    private fun locate(p: Pending, axes: PictureAxes) {
        if (p.view == null) p.view = synchronized(views) { views.remove(p.nanos) ?: nearest(p.nanos) }
        val view = p.view
        // Without the camera's word on this frame: the usual exposure is close enough to follow it.
        val nanos = view?.middleNanos ?: (p.nanos + (lastView?.let { it.middleNanos - it.startNanos } ?: 0L))
        val covered = gyro.rotationAt(nanos, device)
        axes.toPicture(device, p.angle)
        p.known = covered && (view ?: lastView)?.lensStill == true
    }

    /** SurfaceTexture and CaptureResult give the same time; a few microseconds are let through. */
    private fun nearest(nanos: Long): FrameView? {
        val key = views.keys.firstOrNull { abs(it - nanos) < MATCH_NS } ?: return null
        return views.remove(key)
    }

    companion object {
        /** Half a second at 30 fps: every stored frame costs 8 MB at 1080p. */
        const val LOOK_AHEAD = 15

        /** Share of the frame's width and height given up for the correction. */
        const val CROP = 0.12

        const val FRAME_NS = 1e9 / 30
        const val MAX_WAIT_NS = 550_000_000L
        private const val MATCH_NS = 1_000_000L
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
