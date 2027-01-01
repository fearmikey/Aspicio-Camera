package com.fearmikey.camera.data.engine.motion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.domain.model.MotionClip
import java.util.concurrent.Executor

/**
 * Stands between the camera's viewfinder stream and the [viewfinder] on the screen while motion
 * photos are on: every frame is drawn to both the screen and the encoder of a [MotionRecorder], so
 * the camera needs no further stream and its photos stay as they are. (A CameraEffect would do the
 * same, but CameraX refuses effects together with Ultra HDR photos.)
 *
 * One for each Preview, made and released on the main thread. The screen gets its own
 * SurfaceRequest with upright frames; CameraX keeps those classes to its own libraries, hence the
 * suppressed lint check: look here first after a CameraX update.
 *
 * [onFailure] (any thread) is called once when it can't show the viewfinder: bind without it.
 */
@SuppressLint("RestrictedApi")
internal class MotionViewfinder(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val viewfinder: Preview.SurfaceProvider,
    soundWanted: () -> Boolean,
    soundSource: () -> Int,
    /** Zoom past the camera's own, which the screen and the photo crop to. */
    private val extraCrop: () -> Float,
    private val onFailure: (String) -> Unit,
) : Preview.SurfaceProvider {

    private val main: Executor = ContextCompat.getMainExecutor(context)
    private val thread = HandlerThread("MotionGL", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val glExecutor = Executor { handler.post(it) }
    private val gl = MotionGl()
    val recorder = MotionRecorder(MotionSound(context, soundWanted, soundSource), ::drawClipTo)

    /** Main thread. */
    private var closing = false
    private var stream: Size? = null
    private var front = false
    private var aspect: Float? = null
    private var keepMirrored = false

    // GL thread.
    private var inputs = 0
    private var releasing = false
    private var failed = false
    private var clip: MotionGl.Target? = null
    private var unmirror = false
    private var nextClipFrameNs = 0L
    private val matrix = FloatArray(16)
    private val part = FloatArray(16)
    private val clipMatrix = FloatArray(16)

    /** Nothing runs while the app isn't in front. */
    private val lifecycle = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) = recorder.resume()
        override fun onPause(owner: LifecycleOwner) = recorder.pause()
    }

    init {
        handler.post {
            try {
                gl.start()
            } catch (e: Exception) {
                fail("GL setup", e)
            }
        }
        owner.lifecycle.addObserver(lifecycle)
    }

    /** What the photo keeps of the picture ([aspect], long/short; null = all) and whether selfies stay mirrored. Main thread. */
    fun frame(aspect: Float?, keepMirrored: Boolean) {
        this.aspect = aspect
        this.keepMirrored = keepMirrored
        stream?.let { recorder.setUp(it, aspect, front && !keepMirrored) }
    }

    /** A clip for the photo about to be taken, with the phone held at [deviceDegrees]; null while nothing is recorded. */
    fun shot(deviceDegrees: Int, onClip: (Clip?) -> Unit): MotionRecorder.Shot? {
        if (!recorder.ready) return null
        return recorder.Shot(MotionClip.rotation(deviceDegrees, unmirrored = front && !keepMirrored), onClip)
    }

    /** Main thread. The camera may still draw until it has let go of the surface. */
    fun release() {
        if (closing) return
        closing = true
        owner.lifecycle.removeObserver(lifecycle)
        recorder.release()
        handler.post {
            releasing = true
            finishRelease()
        }
    }

    private fun finishRelease() {
        if (!releasing || inputs > 0) return
        runCatching { gl.release() }
        thread.quitSafely()
        Log.i(MotionRecorder.TAG, "Viewfinder released")
    }

    private fun fail(what: String, e: Throwable) {
        if (failed) return
        failed = true
        Log.w(MotionRecorder.TAG, "Motion photos off: $what", e)
        onFailure("$what: ${e.message}")
    }

    override fun onSurfaceRequested(request: SurfaceRequest) {
        if (closing) {
            request.willNotProvideSurface()
            return
        }
        Input(request).open()
    }

    /** From the recorder's thread. */
    private fun drawClipTo(target: MotionRecorder.ClipTarget?) = MotionRecorder.handOver(handler::post) {
        clip?.let { runCatching { gl.close(it) } }
        clip = null
        if (target != null) {
            clip = try {
                gl.open(target.surface, target.width, target.height, waits = true)
            } catch (e: Exception) {
                Log.w(MotionRecorder.TAG, "Encoder surface", e)
                null
            }
            unmirror = target.unmirror
            nextClipFrameNs = 0
        }
    }

    /** One surface for the camera and, behind it, the screen's. */
    private inner class Input(private val request: SurfaceRequest) {
        private val turn = request.camera.cameraInfo.getSensorRotationDegrees(Surface.ROTATION_0)
        private val isFront = request.camera.cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
        private val size = request.resolution
        /** As the frames are for a phone held in its natural position (SurfaceTexture's matrix turns them so). */
        private val upright = if (turn % 180 == 0) size else Size(size.height, size.width)

        // Main thread.
        private var closed = false
        private var screen: SurfaceRequest? = null
        private var info: SurfaceRequest.TransformationInfo? = null

        // GL thread.
        private var screenTarget: MotionGl.Target? = null
        private var texture: SurfaceTexture? = null
        private var textureName = 0

        fun open() {
            stream = upright
            front = isFront
            frame(aspect, keepMirrored)
            request.setTransformationInfoListener(main) {
                info = forScreen(it)
                screen?.updateTransformationInfo(info!!)
            }
            askForScreen()
            handler.post(::openCamera)
        }

        private fun openCamera() {
            if (failed) {
                request.willNotProvideSurface()
                return
            }
            try {
                textureName = gl.newTexture()
                val t = SurfaceTexture(textureName).also { texture = it }
                t.setDefaultBufferSize(size.width, size.height)
                t.setOnFrameAvailableListener({ onFrame(it) }, handler)
                val surface = Surface(t)
                inputs++
                request.provideSurface(surface, glExecutor) {
                    t.setOnFrameAvailableListener(null)
                    texture = null
                    t.release()
                    surface.release()
                    runCatching { gl.deleteTexture(textureName) }
                    inputs--
                    main.execute(::closeScreen)
                    finishRelease()
                }
                Log.i(MotionRecorder.TAG, "Viewfinder $size, shown as $upright")
            } catch (e: Exception) {
                request.willNotProvideSurface()
                fail("camera surface", e)
            }
        }

        private fun closeScreen() {
            closed = true
            screen?.deferrableSurface?.close()
        }

        /** PreviewView asks for a new surface by closing the one it has. */
        private fun askForScreen() {
            if (closed) return
            val ask = SurfaceRequest(
                upright, request.camera, request.isPrimary, request.dynamicRange, request.sessionType, request.expectedFrameRate,
            ) { main.execute(::askForScreen) }
            screen = ask
            info?.let(ask::updateTransformationInfo)
            val deferred = ask.deferrableSurface
            val given = deferred.surface
            given.addListener({
                val surface = runCatching { given.get() }.getOrNull()
                if (surface != null && runCatching { deferred.incrementUseCount() }.isSuccess) {
                    var target: MotionGl.Target? = null
                    handler.post {
                        target = try {
                            gl.open(surface, upright.width, upright.height, waits = false)
                        } catch (e: Exception) {
                            Log.w(MotionRecorder.TAG, "Screen surface", e)
                            null
                        }
                        screenTarget = target
                    }
                    deferred.closeFuture.addListener({
                        val free = Runnable {
                            if (screenTarget === target) screenTarget = null
                            target?.let { runCatching { gl.close(it) } }
                            deferred.decrementUseCount()
                        }
                        // After the release the GL side is gone, and the surface with it.
                        if (!handler.post(free)) deferred.decrementUseCount()
                    }, main)
                }
            }, main)
            deferred.terminationFuture.addListener({ if (screen === ask) askForScreen() }, main)
            viewfinder.onSurfaceRequested(ask)
        }

        /** [info] of the camera's buffers, for frames that are upright already. */
        private fun forScreen(info: SurfaceRequest.TransformationInfo): SurfaceRequest.TransformationInfo {
            val toUpright = android.graphics.Matrix().apply {
                val one = RectF(-1f, -1f, 1f, 1f)
                setRectToRect(RectF(0f, 0f, size.width.toFloat(), size.height.toFloat()), one, android.graphics.Matrix.ScaleToFit.FILL)
                postRotate(turn.toFloat())
                // The viewfinder shows a front camera's picture like a mirror.
                if (isFront) postScale(-1f, 1f)
                postConcat(
                    android.graphics.Matrix().apply {
                        setRectToRect(one, RectF(0f, 0f, upright.width.toFloat(), upright.height.toFloat()), android.graphics.Matrix.ScaleToFit.FILL)
                    },
                )
            }
            val crop = RectF(info.cropRect).also(toUpright::mapRect)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            return SurfaceRequest.TransformationInfo.of(
                Rect().also(crop::round), (360 - display * 90) % 360, info.targetRotation, /* hasCameraTransform = */ false,
                android.graphics.Matrix(info.sensorToBufferTransform).apply { postConcat(toUpright) }, /* mirroring = */ false,
            )
        }

        private fun onFrame(t: SurfaceTexture) {
            if (texture !== t) return
            try {
                gl.idle()
                t.updateTexImage()
            } catch (e: Exception) {
                fail("frame", e)
                return
            }
            t.getTransformMatrix(matrix)
            val target = screenTarget
            if (target != null) {
                try {
                    gl.draw(target, textureName, matrix, nanos = null)
                } catch (e: Exception) {
                    // The screen let go of it between two frames; it asks for a new one when it is back.
                    Log.w(MotionRecorder.TAG, "Screen surface lost: ${e.message}")
                    screenTarget = null
                }
            }
            clip?.let { drawClip(it, t.timestamp) }
        }

        private fun drawClip(target: MotionGl.Target, nanos: Long) {
            if (nanos < nextClipFrameNs) return
            val begin = SystemClock.elapsedRealtimeNanos()
            val (w, h) = MotionClip.visible(upright.width, upright.height, target.width, target.height, extraCrop())
            Matrix.setIdentityM(part, 0)
            Matrix.translateM(part, 0, if (unmirror) (1 + w) / 2 else (1 - w) / 2, (1 - h) / 2, 0f)
            Matrix.scaleM(part, 0, if (unmirror) -w else w, h, 1f)
            Matrix.multiplyMM(clipMatrix, 0, matrix, 0, part, 0)
            try {
                gl.draw(target, textureName, clipMatrix, nanos)
            } catch (e: Exception) {
                Log.w(MotionRecorder.TAG, "Encoder surface lost: ${e.message}")
                runCatching { gl.close(target) }
                clip = null
                return
            }
            // About 30 a second. An encoder that is slow to take them gets fewer, so the viewfinder keeps its pace.
            val took = SystemClock.elapsedRealtimeNanos() - begin
            nextClipFrameNs = nanos + maxOf(CLIP_FRAME_NS, took * 2)
        }
    }

    private companion object {
        /** A little under 1/30 s: frames don't come perfectly evenly. */
        const val CLIP_FRAME_NS = 28_000_000L
    }
}
