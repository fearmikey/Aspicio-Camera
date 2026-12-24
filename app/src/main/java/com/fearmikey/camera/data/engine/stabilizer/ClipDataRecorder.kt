package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.GyroClock

/**
 * Test data ([ClipTrace]) of a clip that the phone's own stabilization handles (or none): what was
 * asked for, what the camera reported per frame, and how the phone moved. Debuggable builds only.
 */
internal class ClipDataRecorder private constructor(
    private val trace: ClipTrace, private val reader: FrameViewReader, context: Context,
) {
    private val thread = HandlerThread("ClipDataGyro").apply { start() }
    private val source = GyroSource(context) { t, x, y, z -> trace.gyro(t, x, y, z) }

    init {
        source.start(Handler(thread.looper))
    }

    /** Camera thread, every frame. */
    fun onResult(request: CaptureRequest, result: TotalCaptureResult) {
        try {
            reader.read(request, result, 1920, 1080)?.let(trace::frame)
        } catch (e: Exception) {
            Log.w("AppStabilizer", "Test data: ${e.message}")
        }
    }

    fun stop() {
        source.stop()
        thread.quitSafely()
        trace.close()
        Log.i("AppStabilizer", "Test data: ${trace.file.name}, ${trace.file.length() / 1024} KB")
    }

    companion object {
        /** Null in release builds: nothing is created there. */
        fun start(context: Context, cameraId: String, name: String, setting: String): ClipDataRecorder? {
            val trace = ClipTrace.start(context, name, setting) ?: return null
            return try {
                val reader = FrameViewReader(context.getSystemService(CameraManager::class.java), cameraId)
                trace.phone(reader.describe(), GyroClock.lateNanos(android.os.Build.MODEL) ?: 0L)
                ClipDataRecorder(trace, reader, context)
            } catch (e: Exception) {
                Log.w("AppStabilizer", "No test data for this clip: ${e.message}")
                trace.close()
                null
            }
        }
    }
}
