package com.fearmikey.camera.data.engine

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.os.SystemClock
import android.util.Log
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import com.fearmikey.camera.data.engine.analysis.SensorFaces
import com.fearmikey.camera.domain.model.ViewfinderMapping

/**
 * The camera's own face detection (Camera2 STATISTICS_FACES), for drawing face boxes at the
 * preview's frame rate: the camera's statistics unit reports faces with every capture result
 * at about no cost to the app, which is what makes face boxes follow a moving head at once
 * (the app's analyzers report a few times a second, a frame or two late).
 *
 * [configure] turns it on (SIMPLE, or FULL where that is all the camera lists) as a request
 * option of the Preview, so it adds no stream and changes nothing about which use cases are
 * bound. [onResult] (camera thread, every preview capture result) turns the faces into a
 * [SensorFaces] update: normalized within the result's crop region, with the session geometry
 * ([ViewfinderMapping.Geometry]) the UI needs to put them on the viewfinder, and the frame's
 * time on the System.nanoTime clock. It also sends one update per bind when the camera has no
 * face detection, because the palm timer's boxes use the geometry too.
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class SensorFaceDetection(private val context: Context) {

    private class CameraInfo(
        val modes: IntArray,
        val mode: Int,
        val sensorOrientation: Int,
        val activeWidth: Int,
        val activeHeight: Int,
        val realtimeTimestamps: Boolean,
    )

    private val cache = HashMap<CameraSelector, CameraInfo?>()
    /** Recent results by sensor timestamp, for the palm timer ([facesFor]). */
    private val history = com.fearmikey.camera.domain.model.CameraFaceHistory()
    @Volatile private var info: CameraInfo? = null
    @Volatile private var geometrySent = false
    @Volatile private var lastHadFaces = false
    private var loggedFaces = -1

    /** Sets the face detection request option on [builder] for [selector]'s camera (main thread). */
    fun configure(builder: Preview.Builder, selector: CameraSelector?) {
        val camera = selector?.let { cache.getOrPut(it) { read(it) } }
        info = camera
        history.clear()
        geometrySent = false
        lastHadFaces = false
        if (camera == null || camera.mode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) return
        Camera2Interop.Extender(builder).setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, camera.mode)
    }

    /** An update for the viewfinder, or null when nothing changed (camera thread). */
    fun onResult(result: CaptureResult, preview: Preview?, front: Boolean): SensorFaces? {
        val camera = info ?: return null
        val supported = camera.mode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF &&
            result.get(CaptureResult.STATISTICS_FACE_DETECT_MODE).let { it != null && it != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF }
        val faces = if (supported) result.get(CaptureResult.STATISTICS_FACES).orEmpty() else emptyArray()
        val confident = faces.filter { it.score >= MIN_SCORE }
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)
            ?: android.graphics.Rect(0, 0, camera.activeWidth, camera.activeHeight)
        if (supported) {
            result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ts ->
                history.add(
                    com.fearmikey.camera.domain.model.CameraFaceHistory.Sample(
                        ts,
                        confident.sortedByDescending { it.bounds.width() * it.bounds.height() }.map { f ->
                            val b = f.bounds
                            ViewfinderMapping.sensorToCrop(b.left, b.top, b.right, b.bottom, crop.left, crop.top, crop.right, crop.bottom)
                        },
                        crop.width(), crop.height(),
                    )
                )
            }
        }
        if (confident.isEmpty() && !lastHadFaces && geometrySent) return null
        val size = preview?.resolutionInfo?.resolution ?: return null
        // The preview size along the crop region's orientation.
        val landscape = crop.width() >= crop.height()
        val (pw, ph) = if ((size.width >= size.height) == landscape) size.width to size.height else size.height to size.width
        val geometry = ViewfinderMapping.Geometry(crop.width(), crop.height(), pw, ph, camera.sensorOrientation, front)
        val rects = confident
            .sortedByDescending { it.bounds.width() * it.bounds.height() }
            .map { f ->
                val b = f.bounds
                ViewfinderMapping.sensorToCrop(b.left, b.top, b.right, b.bottom, crop.left, crop.top, crop.right, crop.bottom)
            }
        val now = System.nanoTime()
        val timeNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            ?.takeIf { camera.realtimeTimestamps }
            ?.let { now - (SystemClock.elapsedRealtimeNanos() - it).coerceIn(0L, MAX_RESULT_AGE_NS) }
            ?: now
        if (rects.size != loggedFaces && (rects.isNotEmpty() || loggedFaces > 0)) {
            loggedFaces = rects.size
            Log.i(TAG, "Camera faces: ${rects.size} (age ${(now - timeNs) / 1_000_000} ms)")
        }
        geometrySent = true
        lastHadFaces = rects.isNotEmpty()
        return SensorFaces(rects, geometry, supported, timeNs)
    }

    /**
     * The camera's faces for the analysis frame taken at [frameTimestampNs] (ImageProxy timestamp
     * = the frame's SENSOR_TIMESTAMP), or null when the palm timer should search faces itself
     * (CameraFaceHistory.facesFor: no face detection, no result within 100 ms, or no face from the
     * camera for a second). Analysis thread.
     */
    fun facesFor(frameTimestampNs: Long): com.fearmikey.camera.domain.model.CameraFaceHistory.Sample? =
        history.facesFor(frameTimestampNs)

    private fun read(selector: CameraSelector): CameraInfo? = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val facing = if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        val chars = LensSelectors.idOf(selector)?.let { manager.getCameraCharacteristics(it) }
            ?: manager.cameraIdList.map { manager.getCameraCharacteristics(it) }
                .firstOrNull { it[CameraCharacteristics.LENS_FACING] == facing }
        chars?.let { c ->
            val modes = c[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES] ?: intArrayOf()
            val max = c[CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT] ?: 0
            val mode = when {
                max <= 0 -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in modes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in modes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
            }
            val active = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]
            val source = c[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE]
            Log.i(
                TAG,
                "Camera face detection: modes ${modes.toList()} (max $max faces) -> " +
                    when (mode) {
                        CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE -> "simple"
                        CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL -> "full"
                        else -> "off, face boxes come from the analyzers"
                    },
            )
            CameraInfo(
                modes, mode,
                c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
                active?.width() ?: 4000, active?.height() ?: 3000,
                source == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read face detection modes: ${e.message}")
        null
    }

    companion object {
        private const val TAG = "SensorFaces"
        /** Face.score is 1..100; 50+ is high confidence. A bit lower keeps faces turned aside. */
        private const val MIN_SCORE = 40
        /** A result older than this is treated as this old (clock offsets never run wild). */
        private const val MAX_RESULT_AGE_NS = 300_000_000L
    }
}
