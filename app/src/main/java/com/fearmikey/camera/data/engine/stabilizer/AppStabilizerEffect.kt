package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.fearmikey.camera.domain.stabilizer.FocalChoice
import com.fearmikey.camera.domain.stabilizer.GyroClock
import com.fearmikey.camera.domain.stabilizer.GyroTrack
import com.fearmikey.camera.domain.stabilizer.LoadGovernor
import com.fearmikey.camera.domain.stabilizer.PanPipeline
import com.fearmikey.camera.domain.stabilizer.PanStabilizer
import com.fearmikey.camera.domain.stabilizer.PictureAxes
import com.fearmikey.camera.domain.stabilizer.AppStabilizerBudget
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** CameraX hands the recorder's stream (only that one: the viewfinder isn't touched) to [processor]. */
internal class AppStabilizerEffect(val processor: AppStabilizerProcessor) :
    CameraEffect(VIDEO_CAPTURE, processor.executor, processor, { processor.fail("CameraX", it) })

/**
 * The app's own video stabilizer between the camera and CameraX's recorder: every frame is copied
 * into a texture at once (the camera gets its buffer back), waits there for half a second of
 * look-ahead, and is drawn corrected into the recorder's surface with its original timestamp, so
 * sound stays in sync and only the file is late, not the viewfinder.
 *
 * [onFailure] (any thread) is called once when it can't go on; the caller binds without it. A
 * failure while recording doesn't stop the recording: frames still go through where possible.
 */
internal class AppStabilizerProcessor(
    private val context: Context,
    val lookAhead: Int,
    private val onFailure: (String) -> Unit,
    /** Any thread: the phone was too slow for a clip ([LoadGovernor.fellBehind]). */
    private val onFellBehind: () -> Unit,
) : SurfaceProcessor {
    private val thread = HandlerThread("AppStabilizerGL", android.os.Process.THREAD_PRIORITY_VIDEO).apply { start() }
    private val sensorThread = HandlerThread("AppStabilizerGyro", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    private val gl = StabilizerGl()
    private val gyro = GyroTrack()
    private val gyroLate = GyroClock.lateNanos(android.os.Build.MODEL) ?: 0L
    private val stabilizer = PanStabilizer(gyro, lookAhead)
    private val slots = AppStabilizerBudget.slots(lookAhead)
    private val pipeline = PanPipeline(stabilizer, slots, Frames())
    private val source = GyroSource(context) { t, x, y, z ->
        gyro.add(t - gyroLate, x, y, z)
        trace?.gyro(t, x, y, z)
    }

    @Volatile private var reader: FrameViewReader? = null
    @Volatile private var streamLong = 0
    @Volatile private var streamShort = 0
    @Volatile private var trace: ClipTrace? = null
    @Volatile private var failed = false
    @Volatile private var sensorOrientation = 90

    // GL thread only.
    private var inputs = 0
    private var output: SurfaceOutput? = null
    private var releasing = false
    private var released = false
    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)
    private var stats = Stats()
    private val directMatrix = FloatArray(16)

    private class Stats {
        var frames = 0; var unknown = 0; var cut = 0; var direct = 0; var estimated = 0; var optical = 0
        /** Time on the GL thread: all of it, taking a frame in, planning, drawing it into the recorder. */
        var allNanos = 0L; var worstNanos = 0L; var drawNanos = 0L; var latchNanos = 0L
        var lenses = LinkedHashSet<String>()
        var sources = LinkedHashMap<FocalChoice.Source, Int>()
    }

    private val started = CompletableFuture<Boolean>()

    init {
        handler.post {
            val ok = try {
                gl.start()
                true
            } catch (e: Throwable) {
                Log.w(TAG, "GL setup failed: ${e.message}")
                failed = true
                false
            }
            started.complete(ok)
        }
    }

    /**
     * Whether GL is set up: true or false (it failed), or null when it isn't done after a short
     * wait, usually none. The camera doesn't wait longer than that; see [whenStarted].
     */
    fun startedSoon(): Boolean? = try {
        started.get(START_WAIT_MS, TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
        null
    }

    /** [then] runs on [executor] with the result of the GL setup. */
    fun whenStarted(executor: Executor, then: (Boolean) -> Unit) {
        started.whenCompleteAsync({ ok, _ -> then(ok == true) }, executor)
    }

    /** Nothing has failed so far: can be bound (again). */
    val usable: Boolean get() = !failed

    /** Points at a camera (the same GL setup is kept across binds). */
    fun camera(cameraId: String, sensorOrientation: Int) {
        this.sensorOrientation = sensorOrientation
        reader = FrameViewReader(context.getSystemService(android.hardware.camera2.CameraManager::class.java), cameraId)
    }

    /** Camera thread: the results of the frames being recorded (also those of the viewfinder only). */
    fun onResult(request: CaptureRequest, result: TotalCaptureResult) {
        if (streamLong == 0) return
        val view = try {
            reader?.read(request, result, streamLong, streamShort)
        } catch (e: Exception) {
            null
        } ?: return
        stabilizer.addView(view)
        pipeline.governor.camera(view.startNanos)
        trace?.frame(view)
    }

    /** A recording begins: the next frame is its first. */
    fun startClip(name: String) {
        val t = ClipTrace.start(context, name, "STANDARD running as the app's own")
        t?.phone(reader?.describe().orEmpty() + "speed check: ${AppStabilizerCheck.speed.value}, look-ahead $lookAhead", gyroLate)
        handler.post {
            trace?.close()
            trace = t
            stats = Stats()
            pipeline.start(mayGiveUp = AppStabilizerCheck.force(context) != AppStabilizerCheck.Force.OWN)
        }
    }

    /** After a pause: frames from before it don't matter for the ones to come. */
    fun resumeClip() {
        handler.post(pipeline::newStretch)
    }

    /**
     * No more look-ahead: the frames still waiting go to the recorder now and later ones go
     * straight through, so a stop or pause isn't held up. [then] runs on the GL thread after that.
     */
    fun flush(then: () -> Unit = {}) {
        handler.post {
            pipeline.startFlush()
            flushStep(then)
        }
    }

    /**
     * One waiting frame at a time, so the frames the camera shot just before the stop get their turn
     * in between: all at once would keep this thread from picking them up, and they'd be lost.
     */
    private fun flushStep(then: () -> Unit) {
        var more = false
        guarded("flush") { if (output != null) more = pipeline.flushStep() }
        if (more) handler.post { flushStep(then) } else then()
    }

    /** The recording's file is done. */
    fun endClip() {
        handler.post {
            val s = stats
            val t = trace
            val governor = pipeline.governor
            trace = null
            if (s.frames > 0) {
                val text = "Clip: ${s.frames} frames, ${s.unknown} without motion data, ${s.cut} held back at the crop limit, " +
                    "${pipeline.dropped + governor.missed} missed, ${s.direct} not stabilized (paused ${governor.giveUps} times, too slow: ${governor.fellBehind}), " +
                    "${s.estimated} without a matching result, ${s.optical} with optical stabilization on, focal length from ${s.sources}, lens ${s.lenses}, GL thread %.1f ms per frame (fetch %.1f, store %.1f, plan %.1f, draw %.1f; worst %.1f)".format(
                        java.util.Locale.ROOT, s.allNanos / 1e6 / s.frames, s.latchNanos / 1e6 / s.frames, pipeline.storeNanos / 1e6 / s.frames,
                        pipeline.planNanos / 1e6 / s.frames, s.drawNanos / 1e6 / s.frames, s.worstNanos / 1e6,
                    )
                Log.i(TAG, text)
                t?.note(text)
                if (governor.fellBehind) onFellBehind()
            }
            t?.close()
            t?.let { Log.i(TAG, "Test data: ${it.file.name}, ${it.file.length() / 1024} KB") }
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released || releasing || failed) {
            request.willNotProvideSurface()
            return
        }
        val size = request.resolution
        val texture = SurfaceTexture(gl.cameraTexture)
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        streamLong = maxOf(size.width, size.height)
        streamShort = minOf(size.width, size.height)
        inputs++
        val gyroOn = source.start(Handler(sensorThread.looper))
        Log.i(TAG, "Input $size, gyro ${if (gyroOn) "on" else "FAILED"}")
        texture.setOnFrameAvailableListener({ onFrame(it) }, handler)
        request.provideSurface(surface, executor) {
            texture.setOnFrameAvailableListener(null)
            texture.release()
            surface.release()
            inputs--
            if (inputs == 0) source.stop()
            Log.i(TAG, "Input $size closed, $inputs left")
            finishRelease()
        }
        if (!gyroOn) fail("gyro", IllegalStateException("the gyroscope didn't start"))
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released || releasing) {
            surfaceOutput.close()
            return
        }
        val surface = surfaceOutput.getSurface(executor) { closeOutput(surfaceOutput) }
        output?.let { closeOutput(it) }
        output = surfaceOutput
        try {
            val size = surfaceOutput.size
            gl.open(surface, size.width, size.height, slots)
            pipeline.newStretch()
            Log.i(TAG, "Output $size, $lookAhead frames of look-ahead (${AppStabilizerBudget.bytes(lookAhead, size.width, size.height) / 1_000_000} MB)")
        } catch (e: Throwable) {
            fail("output", e)
        }
    }

    private fun closeOutput(o: SurfaceOutput) {
        if (output === o) {
            output = null
            stabilizer.reset()
            runCatching { gl.close() }
            Log.i(TAG, "Output closed")
        }
        o.close()
    }

    private fun onFrame(texture: SurfaceTexture) {
        if (released) return
        val begin = SystemClock.elapsedRealtimeNanos()
        guarded("frame") {
            // The newest frame. The camera never waits for this thread: Android runs its streams into
            // GL in asynchronous mode, where a new frame replaces one that wasn't picked up in time.
            texture.updateTexImage()
            val latch = SystemClock.elapsedRealtimeNanos() - begin
            val out = output ?: return
            texture.getTransformMatrix(textureMatrix)
            out.updateTransformMatrix(outputMatrix, textureMatrix)
            stabilizer.configure(out.size.width, out.size.height, PictureAxes.of(outputMatrix, sensorOrientation).also(::logAxes))
            val copied = pipeline.storeNanos
            val planned = pipeline.planNanos
            val drawn = stats.drawNanos
            pipeline.frame(texture.timestamp)
            stats.latchNanos += latch
            trace?.timing(texture.timestamp, begin, latch, pipeline.storeNanos - copied, pipeline.planNanos - planned, stats.drawNanos - drawn)
        }
        val took = SystemClock.elapsedRealtimeNanos() - begin
        stats.allNanos += took
        stats.worstNanos = maxOf(stats.worstNanos, took)
        pipeline.governor.spent(took)
    }

    private inner class Frames : PanPipeline.Output {
        override fun store(slot: Int) = gl.store(slot, outputMatrix)

        override fun draw(frame: PanStabilizer.Drawn, source: FloatArray) {
            val begin = now()
            gl.draw(frame.slot, source, frame.nanos)
            stats.drawNanos += now() - begin
            stats.frames++
            if (!frame.known) stats.unknown++
            if (frame.applied < 1) stats.cut++
            val view = frame.view
            if (view == null || view.estimated) stats.estimated++
            if (view?.lensStill == false) stats.optical++
            view?.lens?.let { stats.lenses.add(it) }
            view?.report?.let { stats.sources.merge(it.source, 1, Int::plus) }
            trace?.drawn(frame)
        }

        override fun drawDirect(nanos: Long) {
            Matrix.multiplyMM(directMatrix, 0, outputMatrix, 0, CENTER_CROP, 0)
            gl.drawDirect(directMatrix, nanos)
            stats.frames++
            stats.direct++
            trace?.direct(nanos)
        }

        override fun phase(phase: LoadGovernor.Phase, nanos: Long) {
            when (phase) {
                LoadGovernor.Phase.EASING ->
                    Log.w(TAG, "Can't keep up (${pipeline.governor.missed} frames missed so far): easing out of stabilizing, time ${pipeline.governor.giveUps}")
                LoadGovernor.Phase.STEADY -> Log.i(TAG, "Keeps up again: stabilizing")
                else -> Unit
            }
            trace?.note("phase $phase $nanos")
        }

        override fun failed(error: Exception) = fail("path", error)

        override fun now() = SystemClock.elapsedRealtimeNanos()
    }

    private var loggedAxes = ""

    private fun logAxes(axes: PictureAxes) {
        val text = axes.toString()
        if (text != loggedAxes) Log.i(TAG, "Picture on the phone: $text")
        loggedAxes = text
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // While stopping, the recorder may already have let go of its surface.
            if (pipeline.flushing) Log.w(TAG, "Last frames ($what): ${e.message}") else fail(what, e)
        }
    }

    /** Reports the first failure. Later frames are still tried: a recording under way goes on. */
    fun fail(what: String, error: Throwable) {
        if (failed) return
        failed = true
        Log.e(TAG, "the app stabilizer failed ($what): ${error.message}", error)
        onFailure("$what: ${error.message}")
    }

    /** Frees everything once CameraX has given back the surfaces. */
    fun release() {
        handler.post {
            releasing = true
            finishRelease()
        }
    }

    private fun finishRelease() {
        if (!releasing || released || inputs > 0) return
        released = true
        source.stop()
        output?.close()
        output = null
        trace?.close()
        trace = null
        runCatching { gl.release() }
        Log.i(TAG, "Released")
        sensorThread.quitSafely()
        thread.quitSafely()
    }

    companion object {
        const val TAG = "AppStabilizer"
        private const val START_WAIT_MS = 100L

        /** The stabilizer's crop without a correction, for texture coordinates. */
        private val CENTER_CROP = FloatArray(16).also {
            Matrix.setIdentityM(it, 0)
            val edge = (PanStabilizer.CROP / 2).toFloat()
            Matrix.translateM(it, 0, edge, edge, 0f)
            Matrix.scaleM(it, 0, 1 - 2 * edge, 1 - 2 * edge, 1f)
        }
    }
}
