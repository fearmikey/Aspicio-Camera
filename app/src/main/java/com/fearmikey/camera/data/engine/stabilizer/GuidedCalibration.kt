package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.data.engine.processing.NativeVisionBridge
import com.fearmikey.camera.domain.stabilizer.FrameView
import com.fearmikey.camera.domain.stabilizer.GuidedDelay
import com.fearmikey.camera.domain.stabilizer.GyroDelay
import com.fearmikey.camera.domain.stabilizer.GyroTrack
import com.fearmikey.camera.domain.stabilizer.PictureAxes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors

/**
 * The camera behind the guided calibration (StabilizerCalibrationActivity): a viewfinder and small frames of its own, apart
 * from the camera screen's. Optical and electronic stabilization are off only between [start] and the end of the
 * measurement; whatever ends it goes through [finish], and closing the camera forgets the request anyway.
 *
 * Main thread unless said otherwise. Frames are compared and forgotten; only numbers are kept.
 */
internal class GuidedCalibration(private val context: Context) {
    sealed interface State {
        /** The camera is being opened, or runs and waits for [start]. */
        data class Ready(val open: Boolean) : State
        data class Measuring(val progress: Float, val hint: GuidedDelay.Hint) : State
        data class Done(val lateMs: Double, val each: List<Double>) : State
        data class Failed(val hint: GuidedDelay.Hint) : State
        /** The camera can't be used now: another app has it, or it failed. */
        data object NoCamera : State
    }

    private val _state = MutableStateFlow<State>(State.Ready(open = false))
    val state: StateFlow<State> = _state

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var released = false
    private val main = ContextCompat.getMainExecutor(context)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "GuidedCalibration") }

    /** One measurement. Its frames' thread only, unless said otherwise. */
    private inner class Run(val reader: FrameViewReader, val axes: PictureAxes, val calibratedFocus: Boolean, val trace: ClipTrace?) : GyroDelay.Rotation {
        private val gyro = GyroTrack(GuidedDelay.GYRO_SAMPLES)
        private val device = DoubleArray(3)
        val guided = GuidedDelay(this)
        val views = java.util.concurrent.ConcurrentHashMap<Long, Pair<FrameView, Float?>>()
        private val sensors = HandlerThread("GuidedCalibrationGyro")
        private val source = GyroSource(context) { t, x, y, z ->
            gyro.add(t, x, y, z)
            trace?.gyro(t, x, y, z)
        }
        private var tracker = 0L
        private var last = 0L
        private val size = IntArray(2)

        private inner class Moved(val from: Long, val to: Long, val shift: FloatArray, val followed: Boolean, val shrunk: Double)
        private val pending = ArrayDeque<Moved>()
        @Volatile var long = 0
        @Volatile var short = 0

        fun begin(): Boolean {
            sensors.start()
            return source.start(Handler(sensors.looper))
        }

        /** Any thread. */
        fun end() {
            source.stop()
            sensors.quitSafely()
            executor.execute {
                if (tracker != 0L) NativeVisionBridge.nativeMotionRelease(tracker)
                tracker = 0L
                trace?.close()
            }
        }

        override fun at(nanos: Long, out: DoubleArray): Boolean = gyro.rotationAt(nanos, device).also { axes.toPicture(device, out) }

        fun frame(image: ImageProxy): GuidedDelay.State? {
            long = maxOf(image.width, image.height)
            short = minOf(image.width, image.height)
            val plane = image.planes[0]
            val gray = GyroDelayAttempt.shrink(plane.buffer, image.width, image.height, plane.rowStride, size) ?: return null
            if (tracker == 0L) tracker = NativeVisionBridge.nativeMotionCreate()
            val nanos = image.imageInfo.timestamp
            val shift = FloatArray(5)
            val followed = NativeVisionBridge.nativeMotionNext(tracker, gray, size[0], size[1], shift)
            if (last != 0L) pending += Moved(last, nanos, shift, followed && nanos - last in 1 until MAX_STEP_NS, long.toDouble() / maxOf(size[0], size[1]))
            last = nanos
            var state: GuidedDelay.State? = null
            // A frame is judged once its result and the gyro samples around it are there.
            while (pending.isNotEmpty() && state !is GuidedDelay.State.Done && state !is GuidedDelay.State.Failed) {
                val m = pending.first()
                val b = views[m.to]
                val probe = DoubleArray(3)
                val complete = b != null && gyro.rotationAt(b.first.middleNanos + (GyroDelay.MAX_MS + 5) * 1_000_000L, probe)
                if (!complete && nanos - m.to < WAIT_NS) break
                pending.removeFirst()
                val a = views.remove(m.from)
                if (b == null) continue
                trace?.moved(m.from, m.to, m.shift[0], m.shift[1], m.shift[2], m.shift[4].toInt(), m.followed, m.shrunk)
                val same = a != null && a.first.lens == b.first.lens && a.first.zoom == b.first.zoom
                val step = if (complete && m.followed && same) {
                    GyroDelay.Step(a!!.first.middleNanos, b.first.middleNanos, m.shift[0].toDouble(), m.shift[1].toDouble(), m.shift[2].toDouble(), b.first.focalPx / m.shrunk)
                } else null
                state = guided.frame(GuidedDelay.Frame(m.to, step, m.shift[4].toInt(), b.first.exposureNanos, b.first.unsteadied && a?.first?.unsteadied == true, b.second))
            }
            if (views.size > 90) views.keys.sorted().dropLast(60).forEach(views::remove)
            return state
        }
    }

    @Volatile private var run: Run? = null

    /** Opens the camera with a viewfinder on [surface]; it stays bound to [owner]'s lifecycle. */
    @OptIn(ExperimentalCamera2Interop::class)
    fun open(owner: LifecycleOwner, surface: Preview.SurfaceProvider) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (released) return@addListener
            try {
                val p = future.get().also { provider = it }
                val view = Preview.Builder().also { b ->
                    Camera2Interop.Extender(b).setSessionCaptureCallback(results)
                }.build().also { it.surfaceProvider = surface }
                val frames = ImageAnalysis.Builder()
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
                    ).build().also { it.setAnalyzer(executor, ::analyze) }
                preview = view
                analysis = frames
                camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, view, frames).also { c ->
                    c.cameraInfo.cameraState.observe(owner) { s ->
                        if (s.error != null) {
                            Log.w(TAG, "Calibration: camera error ${s.error?.code}")
                            finish("camera error", State.NoCamera)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Calibration: no camera", e)
                finish("no camera", State.NoCamera)
            }
        }, main)
    }

    /** Switches both stabilizations off and measures. */
    @OptIn(ExperimentalCamera2Interop::class)
    fun start() {
        val c = camera ?: return
        if (run != null) return
        try {
            val info = Camera2CameraInfo.from(c.cameraInfo)
            val orientation = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val focus = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
            val reader = FrameViewReader(context.getSystemService(android.hardware.camera2.CameraManager::class.java), info.cameraId)
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
            val trace = ClipTrace.start(context, "calibration_$stamp", "guided calibration")
            trace?.phone(reader.describe() + GyroDelays.report(context), 0L)
            val r = Run(
                reader, PictureAxes.ofBuffer(orientation),
                focus != null && focus != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED, trace,
            )
            if (!r.begin()) {
                r.end()
                _state.value = State.Failed(GuidedDelay.Hint.NONE)
                return
            }
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            val optical = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            if (optical?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true) {
                options.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            }
            Camera2CameraControl.from(c.cameraControl).setCaptureRequestOptions(options.build())
            Log.i(TAG, "Calibration: measuring, stabilization off (before: $steadying)")
            lastResult = SystemClock.elapsedRealtime()
            run = r
            _state.value = State.Measuring(0f, GuidedDelay.Hint.NONE)
        } catch (e: Exception) {
            Log.w(TAG, "Calibration: can't start", e)
            finish("can't start: ${e.message}", State.Failed(GuidedDelay.Hint.NONE))
        }
    }

    /** Back to the start of the screen: nothing changes. */
    fun cancel(why: String) {
        if (run != null) finish(why, State.Ready(open = camera != null))
    }

    fun again() {
        if (run == null) _state.value = State.Ready(open = sawResult)
    }

    /**
     * The only way out of a measurement: gives the camera its stabilization back, then shows [next].
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun finish(why: String, next: State) {
        val r = run
        run = null
        if (r != null) {
            camera?.let { Camera2CameraControl.from(it.cameraControl).clearCaptureRequestOptions() }
            checkRestored = true
            r.guided.notes.forEach { r.trace?.note("calibration: $it") }
            r.trace?.note("calibration ended: $why")
            r.end()
            Log.i(TAG, "Calibration ended: $why; stabilization given back")
        }
        _state.value = next
    }

    fun release() {
        released = true
        finish("the screen closed", State.Ready(open = false))
        listOfNotNull(preview, analysis).toTypedArray().let { if (it.isNotEmpty()) provider?.unbind(*it) }
        analysis?.clearAnalyzer()
        camera = null
        executor.shutdown()
    }

    /** Main thread, about once a second while measuring: a camera that went silent must not leave the user waiting. */
    fun watch() {
        if (run != null && SystemClock.elapsedRealtime() - lastResult > SILENT_MS) finish("no frames", State.NoCamera)
    }

    /** Analysis thread. */
    private fun analyze(image: ImageProxy) {
        val r = run
        try {
            val s = r?.frame(image) ?: return
            main.execute { if (run === r) show(s) }
        } catch (e: Exception) {
            Log.w(TAG, "Calibration: frame", e)
            main.execute { if (run === r && r != null) finish("failed: ${e.message}", State.Failed(GuidedDelay.Hint.NONE)) }
        } finally {
            image.close()
        }
    }

    private fun show(s: GuidedDelay.State) {
        when (s) {
            is GuidedDelay.State.Measuring -> _state.value = State.Measuring(s.progress, s.hint)
            is GuidedDelay.State.Done -> {
                val each = s.estimates.map { it.lateMs }
                run?.trace?.note("calibration found %.2f ms +-%.2f".format(java.util.Locale.ROOT, s.lateMs, s.plusMinus))
                GyroDelays.remember("calibration: %.2f ms +-%.2f from ".format(java.util.Locale.ROOT, s.lateMs, s.plusMinus) + each.joinToString(" ") { "%.2f".format(java.util.Locale.ROOT, it) })
                finish("done", State.Done(s.lateMs, each))
                GyroDelays.guided(context, s.lateMs)
            }
            is GuidedDelay.State.Failed -> {
                GyroDelays.remember("calibration: not possible (${s.hint}); ${run?.guided?.notes.orEmpty().takeLast(4).joinToString("; ")}")
                finish("not possible: ${s.hint}", State.Failed(s.hint))
            }
        }
    }

    /** What the camera was asked for and does, for the log. */
    @Volatile private var steadying = "unknown"
    @Volatile private var checkRestored = false
    @Volatile private var lastResult = 0L
    @Volatile private var sawResult = false

    private val results = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResult = SystemClock.elapsedRealtime()
            val r = run
            if (r != null) {
                if (r.long == 0) return
                val view = r.reader.read(request, result, r.long, r.short) ?: return
                val diopters = result[CaptureResult.LENS_FOCUS_DISTANCE]
                r.views[view.startNanos] = view to diopters?.takeIf { r.calibratedFocus }
                if (result.frameNumber % 60 == 0L) r.trace?.note("focused at $diopters diopters, trusted: ${r.calibratedFocus}")
                r.trace?.frame(view)
                return
            }
            val now = "asked optical ${request[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE]}, electronic ${request[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE]}; " +
                "reports optical ${result[CaptureResult.LENS_OPTICAL_STABILIZATION_MODE]}, electronic ${result[CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE]}"
            if (checkRestored) {
                // The first requests after the change may still be the old ones.
                if (++after < 10) return
                checkRestored = false
                after = 0
                Log.i(TAG, "Calibration: stabilization after it: $now (${if (now == steadying) "as before" else "before: $steadying"})")
            }
            steadying = now
            if (!sawResult) {
                sawResult = true
                main.execute { if (_state.value is State.Ready) _state.value = State.Ready(open = true) }
            }
        }
    }
    private var after = 0

    private companion object {
        const val TAG = "AppStabilizer"
        const val MAX_STEP_NS = 110_000_000L
        const val WAIT_NS = 600_000_000L
        const val SILENT_MS = 4_000L
    }
}
