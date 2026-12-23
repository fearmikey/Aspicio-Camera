package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.fearmikey.camera.domain.stabilizer.GyroDelay
import com.fearmikey.camera.domain.stabilizer.PictureAxes

/**
 * Measures the gyro's lateness while Photo shows its viewfinder, from the frames the QR scanner gets anyway: no
 * stream of its own, no change to what the camera does. That only works where nothing steadies the picture. Photo
 * doesn't use electronic stabilization; a lens whose optical stabilization is on is left alone, since
 * switching it off for this would cost the user sharpness.
 */
internal class ViewfinderDelay(private val context: Context) {
    private class Watch(val attempt: GyroDelayAttempt, val reader: FrameViewReader, val source: GyroSource, val thread: HandlerThread, val long: Int, val short: Int)

    @Volatile private var watch: Watch? = null
    @Volatile private var frameLong = 0
    @Volatile private var frameShort = 0
    private var results = 0
    private var runningSince = 0L
    @Volatile private var notBefore = 0L
    private var attempts = 0
    private var toldSteadied = false
    private val size = IntArray(2)

    /** Analysis thread, every frame. Doesn't close it. */
    fun frame(image: ImageProxy) {
        frameLong = maxOf(image.width, image.height)
        frameShort = minOf(image.width, image.height)
        val w = watch ?: return
        if (w.long != frameLong) return
        val plane = image.planes[0]
        if (!plane.buffer.isDirect || plane.pixelStride != 4) return
        val gray = GyroDelayAttempt.shrink(plane.buffer, image.width, image.height, plane.rowStride, size) ?: return
        w.attempt.frame(image.imageInfo.timestamp, gray, size[0], size[1])
    }

    /** A new bind: whatever was running saw another picture. */
    fun reset() {
        stop("the camera was set up anew")
        frameLong = 0
        runningSince = 0L
    }

    /** Photos and other work come first. */
    fun pause(ms: Long, why: String) {
        stop(why)
        notBefore = maxOf(notBefore, SystemClock.elapsedRealtime() + ms)
    }

    @Synchronized
    private fun stop(why: String) {
        val w = watch ?: return
        watch = null
        w.source.stop()
        w.thread.quitSafely()
        if (!w.attempt.done) {
            w.attempt.cancel()
            GyroDelays.remember("viewfinder: stopped, $why")
        }
    }

    /** Camera thread, every result. True about once a second when it is time to call [start]. */
    fun onResult(request: CaptureRequest, result: TotalCaptureResult): Boolean {
        val now = SystemClock.elapsedRealtime()
        watch?.let { w ->
            try {
                w.reader.read(request, result, w.long, w.short)?.let(w.attempt::view)
            } catch (e: Exception) {
                stop("no camera data: ${e.message}")
            }
            return false
        }
        if (runningSince == 0L) runningSince = now
        if (++results % 30 != 0 || frameLong == 0) return false
        return now - runningSince > SETTLE_MS && now > notBefore && attempts < MAX_ATTEMPTS
    }

    /**
     * Main thread. Everything else already speaks for the app's stabilizer, only the delay is missing or due for a look.
     * [latest]: the newest request and result, to see what the camera does right now.
     */
    @Synchronized
    fun start(cameraId: String, sensorOrientation: Int, latest: Pair<CaptureRequest, TotalCaptureResult>) {
        if (watch != null || frameLong == 0) return
        notBefore = SystemClock.elapsedRealtime() + RETRY_MS
        if (!GyroDelays.wants(context) || busyPhone()) return
        val reader = FrameViewReader(context.getSystemService(CameraManager::class.java), cameraId)
        val view = reader.read(latest.first, latest.second, frameLong, frameShort) ?: return
        if (!view.unsteadied) {
            if (!toldSteadied) GyroDelays.remember("viewfinder: not possible at ${view.zoom}x, lens ${view.lens ?: "-"}: the camera steadies it (optical ${view.report?.opticalMode}, electronic ${view.report?.electronicMode})")
            toldSteadied = true
            return
        }
        if (view.zoom < GyroDelayAttempt.MIN_ZOOM || view.exposureNanos > GyroDelayAttempt.MAX_EXPOSURE_NS) return
        attempts++
        val attempt = GyroDelayAttempt(bufferAxes(sensorOrientation), maxOf(1.0, frameLong.toDouble() / GyroDelayAttempt.SMALL_SIDE), inClip = false) { outcome, lens, cost ->
            GyroDelays.add(context, outcome, lens, inClip = false, cost)
            stop("done")
            // Another scene and another hand make a better second opinion than the same one again.
            notBefore = SystemClock.elapsedRealtime() + if (outcome is GyroDelay.Outcome.Found) NEXT_MS else RETRY_MS
        }
        val thread = HandlerThread("GyroDelaySensor").apply { start() }
        val source = GyroSource(context, attempt::gyro)
        if (!source.start(Handler(thread.looper))) {
            thread.quitSafely()
            attempt.cancel()
            return
        }
        watch = Watch(attempt, reader, source, thread, frameLong, frameShort)
    }

    private fun busyPhone(): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return false
        return power.isPowerSaveMode ||
            (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)
    }

    private companion object {
        /** The viewfinder has been up this long: starting the app and settling come first. */
        const val SETTLE_MS = 5_000L
        const val RETRY_MS = 20_000L
        const val NEXT_MS = 90_000L
        const val MAX_ATTEMPTS = 8

        /** The camera's own buffer as the picture: right along its rows, down along its columns. */
        fun bufferAxes(orientation: Int) =
            PictureAxes.of(FloatArray(16).also { it[0] = 1f; it[5] = -1f; it[10] = 1f; it[13] = 1f; it[15] = 1f }, orientation)
    }
}
