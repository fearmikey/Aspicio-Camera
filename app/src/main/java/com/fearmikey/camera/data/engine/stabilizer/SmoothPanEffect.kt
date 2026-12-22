package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.graphics.SurfaceTexture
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
import com.fearmikey.camera.domain.stabilizer.GyroTrack
import com.fearmikey.camera.domain.stabilizer.LoadGovernor
import com.fearmikey.camera.domain.stabilizer.PanStabilizer
import com.fearmikey.camera.domain.stabilizer.PictureAxes
import com.fearmikey.camera.domain.stabilizer.SmoothPanBudget
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** CameraX hands the recorder's stream (only that one: the viewfinder isn't touched) to [processor]. */
internal class SmoothPanEffect(val processor: SmoothPanProcessor) :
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
internal class SmoothPanProcessor(
    private val context: Context,
    private val lookAhead: Int,
    private val onFailure: (String) -> Unit,
    /** Any thread: a clip had to give up stabilizing because the phone couldn't keep up. */
    private val onFellBehind: () -> Unit,
) : SurfaceProcessor {
    private val thread = HandlerThread("SmoothPanGL", android.os.Process.THREAD_PRIORITY_VIDEO).apply { start() }
    private val sensorThread = HandlerThread("SmoothPanGyro", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    private val gl = StabilizerGl()
    private val gyro = GyroTrack()
    private val stabilizer = PanStabilizer(gyro, lookAhead)
    private val slots = SmoothPanBudget.slots(lookAhead)
    private val source = GyroSource(context) { t, x, y, z ->
        gyro.add(t, x, y, z)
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
    private var flushing = false
    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)
    private var freeSlots = ArrayDeque<Int>()
    private var stats = Stats()
    @Volatile private var governor = LoadGovernor()
    private val directMatrix = FloatArray(16)

    private class Stats {
        var frames = 0; var unknown = 0; var cut = 0; var dropped = 0; var direct = 0
        /** Time on the GL thread: all of it, taking a frame in, planning, drawing it into the recorder. */
        var allNanos = 0L; var worstNanos = 0L; var storeNanos = 0L; var planNanos = 0L; var drawNanos = 0L
        var lenses = LinkedHashSet<String>()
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

    /** Points at a camera (the same GL setup is kept across binds). */
    fun camera(cameraId: String, sensorOrientation: Int) {
        this.sensorOrientation = sensorOrientation
        reader = FrameViewReader(context.getSystemService(android.hardware.camera2.CameraManager::class.java), cameraId)
    }

    /** Camera thread: the results of the frames being recorded (also those of the viewfinder only). */
    fun onResult(result: TotalCaptureResult) {
        if (streamLong == 0) return
        val view = try {
            reader?.read(result, streamLong, streamShort)
        } catch (e: Exception) {
            null
        } ?: return
        stabilizer.addView(view)
        governor.camera(view.startNanos)
        trace?.frame(view)
    }

    /** A recording begins: the next frame is its first. */
    fun startClip(name: String) {
        val t = ClipTrace.start(context, name)
        handler.post {
            trace?.close()
            trace = t
            stats = Stats()
            governor = LoadGovernor(mayGiveUp = !SmoothPanCheck.forcedThroughout(context))
            newStretch()
        }
    }

    /** After a pause: frames from before it don't matter for the ones to come. */
    fun resumeClip() {
        handler.post(::newStretch)
    }

    private fun newStretch() {
        flushing = false
        stabilizer.reset()
        freeSlots = ArrayDeque((0 until slots).toList())
        // Giving up lasts for the clip; after a pause there is nothing left to ease out of.
        governor.drained()
    }

    /**
     * No more look-ahead: the frames still waiting go to the recorder now and later ones go
     * straight through, so a stop or pause isn't held up. [then] runs on the GL thread after that.
     */
    fun flush(then: () -> Unit = {}) {
        handler.post {
            flushing = true
            guarded("flush") { drawDue(pace = Int.MAX_VALUE) }
            then()
        }
    }

    /** The recording's file is done. */
    fun endClip() {
        handler.post {
            val s = stats
            val t = trace
            trace = null
            if (s.frames > 0) {
                val text = "Clip: ${s.frames} frames, ${s.unknown} without motion data, ${s.cut} held back at the crop limit, " +
                    "${s.dropped + governor.missed} missed (too slow), ${s.direct} not stabilized (gave up: ${governor.phase != LoadGovernor.Phase.STEADY}), lens ${s.lenses}, GL thread %.1f ms per frame (store %.1f, plan %.1f, draw %.1f; worst %.1f)".format(
                        java.util.Locale.ROOT, s.allNanos / 1e6 / s.frames, s.storeNanos / 1e6 / s.frames,
                        s.planNanos / 1e6 / s.frames, s.drawNanos / 1e6 / s.frames, s.worstNanos / 1e6,
                    )
                Log.i(TAG, text)
                t?.note(text)
                if (governor.phase != LoadGovernor.Phase.STEADY) onFellBehind()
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
            newStretch()
            Log.i(TAG, "Output $size, $lookAhead frames of look-ahead (${SmoothPanBudget.bytes(lookAhead, size.width, size.height) / 1_000_000} MB)")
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
            val out = output ?: return
            val before = governor.phase
            governor.arrive(texture.timestamp)
            if (governor.phase != before) {
                Log.w(TAG, "Can't keep up (${governor.missed} frames missed so far): easing out of stabilizing this clip")
                trace?.note("gave up at ${texture.timestamp}")
                stabilizer.letGo()
            }
            texture.getTransformMatrix(textureMatrix)
            out.updateTransformMatrix(outputMatrix, textureMatrix)
            stabilizer.configure(out.size.width, out.size.height, PictureAxes.of(outputMatrix, sensorOrientation).also(::logAxes))
            if (governor.phase == LoadGovernor.Phase.DIRECT) {
                Matrix.multiplyMM(directMatrix, 0, outputMatrix, 0, CENTER_CROP, 0)
                gl.drawDirect(directMatrix, texture.timestamp)
                stats.frames++
                stats.direct++
                return@guarded
            }
            val slot = freeSlots.removeFirstOrNull()
            if (slot == null) {
                stats.dropped++
                return
            }
            try {
                gl.store(slot, outputMatrix)
            } catch (e: Exception) {
                freeSlots.addLast(slot)
                throw e
            }
            stabilizer.addFrame(slot, texture.timestamp)
            stats.storeNanos += SystemClock.elapsedRealtimeNanos() - begin
            drawDue(pace = MAX_DRAWS)
        }
        val took = SystemClock.elapsedRealtimeNanos() - begin
        stats.allNanos += took
        stats.worstNanos = maxOf(stats.worstNanos, took)
        governor.spent(took)
    }

    private var loggedAxes = ""

    private fun logAxes(axes: PictureAxes) {
        val text = axes.toString()
        if (text != loggedAxes) Log.i(TAG, "Picture on the phone: $text")
        loggedAxes = text
    }

    /** Draws what is due, at most [pace] frames: a frame that has to wait goes with the next one. */
    private fun drawDue(pace: Int) {
        if (stabilizer.eased) governor.eased()
        val draining = governor.phase == LoadGovernor.Phase.DRAINING
        // Using up the waiting frames two for one: half the frame rate for half a second, no jump.
        if (draining && !flushing && stabilizer.stored > 1) freeSlots.addLast(stabilizer.drop())
        var drawn = 0
        while (output != null && drawn < (if (draining && !flushing) 1 else pace) && stabilizer.due(flushing || draining)) {
            drawn++
            val begin = SystemClock.elapsedRealtimeNanos()
            val d = try {
                stabilizer.draw()
            } catch (e: Exception) {
                fail("path", e)
                stabilizer.drawPlain()
            }
            freeSlots.addLast(d.slot)
            val planned = SystemClock.elapsedRealtimeNanos()
            gl.draw(d.slot, stabilizer.warp.source, d.nanos)
            stats.planNanos += planned - begin
            stats.drawNanos += SystemClock.elapsedRealtimeNanos() - planned
            stats.frames++
            if (!d.known) stats.unknown++
            if (d.applied < 1) stats.cut++
            d.view?.lens?.let { stats.lenses.add(it) }
            trace?.drawn(d)
        }
        if (draining && stabilizer.stored == 0) governor.drained()
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // While stopping, the recorder may already have let go of its surface.
            if (flushing) Log.w(TAG, "Last frames ($what): ${e.message}") else fail(what, e)
        }
    }

    /** Reports the first failure. Later frames are still tried: a recording under way goes on. */
    fun fail(what: String, error: Throwable) {
        if (failed) return
        failed = true
        Log.e(TAG, "Smooth pan failed ($what): ${error.message}", error)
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
        const val TAG = "SmoothPan"
        private const val START_WAIT_MS = 100L
        private const val MAX_DRAWS = 2

        /** The stabilizer's crop without a correction, for texture coordinates. */
        private val CENTER_CROP = FloatArray(16).also {
            Matrix.setIdentityM(it, 0)
            val edge = (PanStabilizer.CROP / 2).toFloat()
            Matrix.translateM(it, 0, edge, edge, 0f)
            Matrix.scaleM(it, 0, 1 - 2 * edge, 1 - 2 * edge, 1f)
        }
    }
}
