package com.fearmikey.camera.data.engine.stabilizer

import android.os.Debug
import android.os.Process
import com.fearmikey.camera.data.engine.processing.NativeVisionBridge
import com.fearmikey.camera.domain.stabilizer.FrameView
import com.fearmikey.camera.domain.stabilizer.GyroDelay
import com.fearmikey.camera.domain.stabilizer.GyroTrack
import com.fearmikey.camera.domain.stabilizer.PictureAxes
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * One silent attempt to measure the gyro's lateness ([GyroDelay]) during a clip the app stabilizes: takes small gray frames, the camera's word on them and
 * gyro samples for some seconds, and answers once. A frame is compared with the next one and forgotten; only
 * how far the picture moved is kept, in memory, until the answer.
 */
internal class GyroDelayAttempt(
    private val axes: PictureAxes,
    /** Pixels of the stream the [FrameView]s are for, over pixels of the small frames. */
    private val shrunk: Double,
    /** On this attempt's own thread, once, unless [cancel]led before. */
    private val onDone: (GyroDelay.Outcome, lens: String?, cost: String) -> Unit,
) {
    private class Moved(val from: Long, val to: Long, val shift: FloatArray)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            it.run()
        }, "GyroDelay")
    }
    /** The gyro as stamped by the phone, nothing taken off. */
    private val gyro = GyroTrack()
    private val views = ConcurrentHashMap<Long, FrameView>()
    private val waiting = AtomicInteger()
    @Volatile var done = false
        private set

    // The executor's thread only.
    private var tracker = 0L
    private var last = 0L
    private val moved = ArrayList<Moved>()
    private var first = 0L
    private var frames = 0
    private var spent = 0L

    /** Sensor thread. */
    fun gyro(nanos: Long, x: Float, y: Float, z: Float) = gyro.add(nanos, x, y, z)

    /** Camera thread. */
    fun view(view: FrameView) {
        if (!done) views[view.startNanos] = view
    }

    /** A small gray frame, handed over for good. Dropped when this thread is behind: it never holds anything up. */
    fun frame(nanos: Long, gray: ByteArray, width: Int, height: Int) {
        if (done || waiting.get() >= 2) return
        waiting.incrementAndGet()
        run {
            waiting.decrementAndGet()
            if (!done) compare(nanos, gray, width, height)
        }
    }

    fun cancel() {
        done = true
        run { close() }
        executor.shutdown()
    }

    private fun run(work: () -> Unit) {
        try {
            executor.execute(work)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return
        }
    }

    private fun compare(nanos: Long, gray: ByteArray, width: Int, height: Int) {
        // Its share of the processor counts, not the time it waits for one.
        val begin = Debug.threadCpuTimeNanos()
        if (tracker == 0L) tracker = NativeVisionBridge.nativeMotionCreate()
        if (first == 0L) first = nanos
        val shift = FloatArray(5)
        val usable = NativeVisionBridge.nativeMotionNext(tracker, gray, width, height, shift)
        if (usable && last != 0L && nanos - last in 1 until MAX_STEP_NS) moved += Moved(last, nanos, shift)
        last = nanos
        frames++
        spent += Debug.threadCpuTimeNanos() - begin
        val slow = frames >= 20 && spent / frames > MAX_FRAME_NS
        if (moved.size >= STEPS || nanos - first > LONGEST_NS || slow) {
            // The last frames' results may still be on their way.
            Thread.sleep(150)
            answer(slow)
        }
    }

    private fun answer(slow: Boolean) {
        if (done) return
        val begin = Debug.threadCpuTimeNanos()
        val lenses = HashMap<String?, Int>()
        val steps = moved.mapNotNull { m ->
            val a = views[m.from] ?: return@mapNotNull null
            val b = views[m.to] ?: return@mapNotNull null
            // Same lens and zoom, nothing else steadying the picture, and little blur.
            if (!a.unsteadied || !b.unsteadied || a.lens != b.lens || a.zoom != b.zoom || b.zoom < MIN_ZOOM || b.exposureNanos > MAX_EXPOSURE_NS) return@mapNotNull null
            lenses.merge(b.lens, 1, Int::plus)
            GyroDelay.Step(a.middleNanos, b.middleNanos, m.shift[0].toDouble(), m.shift[1].toDouble(), m.shift[2].toDouble(), b.focalPx / shrunk)
        }
        val device = DoubleArray(3)
        val outcome = if (slow) GyroDelay.Outcome.Refused(GyroDelay.Reason.FEW_STEPS, "too slow: %.1f ms per frame".format(java.util.Locale.ROOT, spent / 1e6 / frames))
        else GyroDelay.estimate(steps) { nanos, out -> gyro.rotationAt(nanos, device).also { axes.toPicture(device, out) } }
        val cost = "%d frames, %d moves, %d steps, %.1f ms CPU per frame, %.0f ms to answer".format(
            Locale.ROOT, frames, moved.size, steps.size, spent / 1e6 / frames.coerceAtLeast(1), (Debug.threadCpuTimeNanos() - begin) / 1e6)
        done = true
        close()
        onDone(outcome, lenses.maxByOrNull { it.value }?.key, cost)
        executor.shutdown()
    }

    private fun close() {
        if (tracker != 0L) NativeVisionBridge.nativeMotionRelease(tracker)
        tracker = 0L
        moved.clear()
        views.clear()
    }

    companion object {
        const val SMALL_SIDE = 320
        private const val STEPS = 150
        private const val LONGEST_NS = 12_000_000_000L
        private const val MAX_STEP_NS = 110_000_000L
        /** Processor time per frame, a quarter of the frame's: a phone that needs more isn't one the app's stabilizer runs on. */
        private const val MAX_FRAME_NS = 8_000_000L
        /** The ultra-wide isn't asked: it may differ, and shows too little of a hand's movement. */
        const val MIN_ZOOM = 0.95f
        const val MAX_EXPOSURE_NS = 21_000_000L

        /** Gray copy of an RGBA frame, at most [SMALL_SIDE] long; its size in [size]. Null when it can't be read. */
        fun shrink(rgba: ByteBuffer, width: Int, height: Int, stride: Int, size: IntArray): ByteArray? {
            val scale = minOf(1.0, SMALL_SIDE.toDouble() / maxOf(width, height))
            size[0] = Math.round(width * scale).toInt()
            size[1] = Math.round(height * scale).toInt()
            val gray = ByteArray(size[0] * size[1])
            return gray.takeIf { NativeVisionBridge.nativeMotionShrink(rgba, width, height, stride, it, size[0], size[1]) }
        }
    }
}
