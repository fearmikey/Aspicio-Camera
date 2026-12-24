package com.fearmikey.camera.domain.stabilizer

/**
 * What happens to each frame of a recording: stored, planned and drawn half a second later, or
 * sent straight through while the phone can't keep up ([LoadGovernor]). No Android types, so
 * tools/pan-harness and the unit tests run exactly what the app runs. One thread (GL).
 */
class PanPipeline(
    private val stabilizer: PanStabilizer,
    private val slots: Int,
    private val output: Output,
) {
    interface Output {
        /** Copies the camera's current frame into stored frame [slot]. */
        fun store(slot: Int)

        /** Draws a stored frame through the grid [source] into the recorder. */
        fun draw(frame: PanStabilizer.Drawn, source: FloatArray)

        /** Draws the camera's current frame, stamped [nanos], with the plain center crop into the recorder. */
        fun drawDirect(nanos: Long)

        /** The load protection moved on to [phase] at the frame of [nanos]. */
        fun phase(phase: LoadGovernor.Phase, nanos: Long)

        /** A frame couldn't be planned and is drawn plain. */
        fun failed(error: Exception)

        /** For the timing log. */
        fun now(): Long
    }

    @Volatile var governor = LoadGovernor()
        private set
    private var freeSlots = ArrayDeque<Int>()
    private var lastDrawn = 0L

    var flushing = false
        private set

    /** Frames left out because no slot was free. */
    var dropped = 0
        private set
    var storeNanos = 0L
        private set
    var planNanos = 0L
        private set

    /** A recording begins. */
    fun start(mayGiveUp: Boolean) {
        governor = LoadGovernor(mayGiveUp)
        dropped = 0
        storeNanos = 0L
        planNanos = 0L
        newStretch()
    }

    /** Frames from before (a pause) don't matter for the ones to come. */
    fun newStretch() {
        flushing = false
        stabilizer.reset()
        freeSlots = ArrayDeque((0 until slots).toList())
        // Nothing is left to ease out of.
        governor.drained()
    }

    /** A frame shot at [nanos] is there. The caller reports the time it took to [LoadGovernor.spent]. */
    fun frame(nanos: Long) {
        val begin = output.now()
        val before = governor.phase
        governor.arrive(nanos)
        if (governor.phase != before) {
            if (governor.phase == LoadGovernor.Phase.STEADY) stabilizer.takeHold() else stabilizer.letGo()
            output.phase(governor.phase, nanos)
        }
        if (governor.phase == LoadGovernor.Phase.DIRECT) {
            output.drawDirect(nanos)
            return
        }
        val slot = freeSlots.removeFirstOrNull()
        if (slot == null) {
            dropped++
            return
        }
        try {
            output.store(slot)
        } catch (e: Exception) {
            freeSlots.addLast(slot)
            throw e
        }
        stabilizer.addFrame(slot, nanos)
        storeNanos += output.now() - begin
        // While the waiting frames are handed over ([flushStep]) the encoder is busy and each draw can
        // wait for it: two in a row would take longer than a frame, and the camera's next one be lost.
        drawDue(if (flushing) 1 else MAX_DRAWS)
    }

    /** No more look-ahead: the waiting frames go out with [flushStep], later ones as they come. */
    fun startFlush() {
        flushing = true
    }

    /** Draws one waiting frame. False when none is left, or something new began meanwhile. */
    fun flushStep(): Boolean {
        if (!flushing) return false
        drawDue(1)
        return stabilizer.stored > 0
    }

    /** Draws what is due, at most [pace] frames: a frame that has to wait goes with the next one. */
    private fun drawDue(pace: Int) {
        if (stabilizer.eased) governor.eased()
        val draining = governor.phase == LoadGovernor.Phase.DRAINING
        // Using up the waiting frames two for one: half the frame rate for half a second, no jump.
        if (draining && !flushing && stabilizer.stored > 1) freeSlots.addLast(stabilizer.drop())
        var drawn = 0
        while (drawn < (if (draining && !flushing) 1 else pace) && stabilizer.due(flushing || draining)) {
            drawn++
            val begin = output.now()
            val d = try {
                stabilizer.draw()
            } catch (e: Exception) {
                output.failed(e)
                stabilizer.drawPlain()
            }
            freeSlots.addLast(d.slot)
            planNanos += output.now() - begin
            output.draw(d, stabilizer.warp.source)
            lastDrawn = d.nanos
        }
        if (draining && stabilizer.stored == 0) {
            val before = governor.phase
            governor.drained()
            if (governor.phase != before) output.phase(governor.phase, lastDrawn)
        }
    }

    private companion object {
        const val MAX_DRAWS = 2
    }
}
