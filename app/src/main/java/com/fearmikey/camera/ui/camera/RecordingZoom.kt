package com.fearmikey.camera.ui.camera

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import com.fearmikey.camera.domain.model.ZoomMotion

/**
 * Runs the [ZoomMotion] of a recording on its own thread, a new zoom every [TICK_MS].
 *
 * Not on the display clock: the main thread draws the zoom row at the same time and was up to four
 * display frames late, so recorded frames showed no zoom change and then a triple one
 * (ZoomPacingTest reproduces it). Not once per camera frame either: whether a request makes it
 * into the next frame depends on a phase the app doesn't know, and with an unlucky one every
 * fourth frame hitches. Several updates per camera frame can't miss one.
 *
 * All callbacks run with the lock held, so nothing is sent after [stop] returns. They must be quick.
 */
class RecordingZoom(
    /** Sends a ratio to the camera (zoom thread). */
    private val setZoom: (Float) -> Unit,
    /** The zoom for the UI, at most every [SHOW_MS] (zoom thread): redrawing it more often only costs time. */
    private val show: (Float) -> Unit,
    /** A move begins (true, caller's thread) or has arrived or been stopped (false). */
    private val onMove: (Boolean) -> Unit,
) {
    private val lock = Any()
    private var motion: ZoomMotion? = null
    private var lastNanos = 0L
    private var shownMs = 0L
    private var handler: Handler? = null
    private val tick = Runnable { step() }

    /** Reads the running motion; null when the zoom stands still. */
    fun <T> read(block: (ZoomMotion) -> T): T? = synchronized(lock) { motion?.let(block) }

    /** Gives the zoom a new target. A running move keeps its position and speed, else one starts at [from]. */
    fun steer(from: Float, min: Float, max: Float, block: (ZoomMotion) -> Unit): Unit = synchronized(lock) {
        val running = motion
        if (running != null) {
            block(running)
            return
        }
        motion = ZoomMotion(from, min, max).also(block)
        lastNanos = SystemClock.elapsedRealtimeNanos()
        shownMs = 0L
        onMove(true)
        val h = handler ?: HandlerThread("RecordingZoom", Process.THREAD_PRIORITY_URGENT_DISPLAY).run {
            start()
            Handler(looper)
        }.also { handler = it }
        h.post(tick)
        Unit
    }

    private fun step(): Unit = synchronized(lock) {
        val m = motion ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val ratio = m.step((now - lastNanos) / 1e9)
        lastNanos = now
        setZoom(ratio)
        if (m.settled) {
            finish(ratio)
            return
        }
        val nowMs = now / 1_000_000
        if (nowMs - shownMs >= SHOW_MS) {
            shownMs = nowMs
            show(ratio)
        }
        handler?.postDelayed(tick, TICK_MS)
        Unit
    }

    /** Ends a running move where it is. */
    fun stop(): Unit = synchronized(lock) { motion?.let { finish(it.ratio) } }

    private fun finish(ratio: Float) {
        motion = null
        handler?.removeCallbacks(tick)
        show(ratio)
        onMove(false)
    }

    /** Stops and ends the thread. */
    fun close(): Unit = synchronized(lock) {
        stop()
        handler?.looper?.quitSafely()
        handler = null
    }

    companion object {
        const val TICK_MS = 10L
        const val SHOW_MS = 100L
    }
}
