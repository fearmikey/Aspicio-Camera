package com.fearmikey.camera.data.engine

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.fearmikey.camera.data.repository.NightTestData
import com.fearmikey.camera.domain.model.NightTestSeries

/**
 * Takes the pictures of a [NightTestSeries] in a Night photo's session, once the photo's own frames are
 * merged (debug builds with "Save Night test data" on). Each step is shot until the lens has arrived, and its last frame is
 * kept. Everything runs on [handler]; [onDone] is called exactly once, whatever goes wrong: the photo waits for it.
 */
internal class NightTestSeriesCapture(
    private val session: CameraCaptureSession,
    private val handler: Handler,
    private val surface: Surface,
    private val steps: List<NightTestSeries.Step>,
    private val focusStep: Float,
    private val frameNs: Long,
    private val data: NightTestData,
    /** [Boolean]: start the autofocus search with this frame. */
    private val request: (NightTestSeries.Step, Boolean) -> CaptureRequest,
    private val onDone: () -> Unit,
) {
    private var index = -1
    /** Callbacks of an earlier burst (or of the photo's) don't count. */
    private var burst = 0
    private var pending = 0
    private var stepStartMs = 0L
    private val startMs = SystemClock.elapsedRealtime()
    private var latest: Image? = null
    private var last: CaptureResult? = null
    private var ended = false

    fun start() {
        data.event("test series: ${steps.size} pictures, lens step $focusStep dpt")
        guarded { next() }
    }

    /** Takes over [image], as long as the series runs. */
    fun image(image: Image) {
        if (ended) {
            image.close()
            return
        }
        latest?.close()
        latest = image
        guarded { check() }
    }

    private fun next() {
        latest?.close()
        latest = null
        index++
        if (index >= steps.size) return finish("complete")
        if (SystemClock.elapsedRealtime() - startMs > MAX_MS) return finish("out of time after $index pictures")
        stepStartMs = SystemClock.elapsedRealtime()
        shoot(NightTestSeries.framesPerStep(frameNs), search = steps[index].kind == NightTestSeries.Kind.AUTOFOCUS)
    }

    private fun shoot(frames: Int, search: Boolean) {
        val mine = ++burst
        pending = frames
        last = null
        val step = steps[index]
        session.captureBurst(List(frames) { request(step, search && it == 0) }, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                if (mine != burst || ended) return
                pending--
                last = result
                data.note(
                    "series $index frame: timestamp=${result[CaptureResult.SENSOR_TIMESTAMP]} focus_dpt=${result[CaptureResult.LENS_FOCUS_DISTANCE]} " +
                        "lens_state=${result[CaptureResult.LENS_STATE]} af_state=${result[CaptureResult.CONTROL_AF_STATE]}"
                )
                guarded { check() }
            }

            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                if (mine != burst || ended) return
                pending--
                guarded { check() }
            }

            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                if (mine == burst && !ended && target == surface) Log.w(TAG, "Series $index: a picture was lost")
            }
        }, handler)
        handler.postDelayed({
            if (mine == burst && !ended) {
                data.note("series $index (${step.label}): no picture in time")
                guarded { next() }
            }
        }, frames * frameNs / 1_000_000 + LATE_MS)
    }

    /** Once a burst is complete: keeps its last frame, or shoots on while the lens is on its way. */
    private fun check() {
        if (pending > 0 || index !in steps.indices) return
        val result = last ?: return next()
        val image = latest ?: return
        // The result of a frame can come before its picture.
        if (image.timestamp != result[CaptureResult.SENSOR_TIMESTAMP]) return
        val step = steps[index]
        val tookMs = SystemClock.elapsedRealtime() - stepStartMs
        val moving = result[CaptureResult.LENS_STATE]?.let { it == CaptureResult.LENS_STATE_MOVING }
        val there = if (step.kind == NightTestSeries.Kind.AUTOFOCUS) {
            val af = result[CaptureResult.CONTROL_AF_STATE]
            moving != true && (af == null || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
        } else {
            NightTestSeries.arrived(step.focus, result[CaptureResult.LENS_FOCUS_DISTANCE], moving, focusStep)
        }
        if (!there && tookMs < if (step.kind == NightTestSeries.Kind.AUTOFOCUS) SEARCH_MS else ARRIVE_MS) {
            return shoot(2, search = false)
        }
        data.seriesPicture(index, step, image, result, there, tookMs)
        next()
    }

    private fun finish(why: String) {
        if (ended) return
        ended = true
        burst++
        latest?.close()
        latest = null
        data.event("test series $why, ${SystemClock.elapsedRealtime() - startMs} ms")
        Log.i(TAG, "Night test series $why: ${SystemClock.elapsedRealtime() - startMs} ms")
        onDone()
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.w(TAG, "Night test series ended", e)
            finish("ended by $e")
        }
    }

    companion object {
        private const val TAG = "NightTestSeries"

        /** No step starts later than this. */
        private const val MAX_MS = 12_000L
        private const val LATE_MS = 1_500L
        private const val ARRIVE_MS = 700L
        private const val SEARCH_MS = 1_800L
    }
}
