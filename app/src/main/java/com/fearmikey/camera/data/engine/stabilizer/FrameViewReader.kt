package com.fearmikey.camera.data.engine.stabilizer

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.FocalChoice
import com.fearmikey.camera.domain.stabilizer.FrameView
import com.fearmikey.camera.domain.stabilizer.LensView

/**
 * Turns capture results into [FrameView]s: timing, and pixels per radian of the lens in use. On a
 * logical camera (several lenses behind one zoom) Android 15+ reports the crop on the active lens's
 * own sensor; the main lens and the zoom ratio give nearly the same number, and the last word
 * ([FocalChoice]). Camera thread.
 */
internal class FrameViewReader(private val manager: CameraManager, private val cameraId: String) {
    private class Lens(val focalMm: Float?, val sensorWidthMm: Float, val pixelWidth: Int, val active: Rect, val optical: Boolean)

    private val lenses = HashMap<String, Lens?>()

    private val choice = FocalChoice()

    /**
     * The lens the zoom ratio counts from. A logical camera describes its main lens's sensor, but may
     * list the focal lengths of all its lenses: then the lens with that sensor knows its own.
     */
    private val mainLens: Lens? by lazy {
        val logical = lens(cameraId) ?: return@lazy null
        val c = manager.getCameraCharacteristics(cameraId)
        val single = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.size == 1
        if (single) logical else c.physicalCameraIds.mapNotNull(::lens).firstOrNull {
            it.sensorWidthMm == logical.sensorWidthMm && it.pixelWidth == logical.pixelWidth
        }
    }

    private fun lens(id: String): Lens? = lenses.getOrPut(id) {
        try {
            val c = manager.getCameraCharacteristics(id)
            Lens(
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull(),
                c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]!!.width,
                c[CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE]!!.width,
                c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!,
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
            )
        } catch (e: Exception) {
            Log.w(TAG, "No lens data for camera $id: ${e.message}")
            null
        }
    }

    /** Null when the result lacks what the stabilizer needs. [long] x [short]: the video stream. */
    fun read(request: CaptureRequest, result: TotalCaptureResult, long: Int, short: Int): FrameView? {
        val start = result[CaptureResult.SENSOR_TIMESTAMP] ?: return null
        // This frame's own zoom: during a glide it differs from frame to frame, and from what was asked for.
        val zoom = result[CaptureResult.CONTROL_ZOOM_RATIO]
        val active = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]
        val focalMm = result[CaptureResult.LENS_FOCAL_LENGTH]
        val reported = onActiveLens(result, active, focalMm, long, short)
        val nominal = onActiveLens(result, active, active?.let(::lens)?.focalMm, long, short)
        val main = zoom?.let { onMainLens(it, long, short) }
        val picked = choice.pick(reported, nominal, main) ?: return null
        // Without its crop, the active lens still tells how many of its rows the picture takes.
        val view = if (picked.source != FocalChoice.Source.MAIN) picked.view else active?.let(::lens)?.let { l ->
            l.focalMm?.let { LensView.withRowsOf(picked.view, it, l.sensorWidthMm, l.pixelWidth, l.active.height(), short) }
        } ?: picked.view
        if (picked.source != lastSource) {
            lastSource = picked.source
            Log.i(TAG, "Pixels per radian from ${picked.source} at ${zoom}x on lens $active: active ${reported?.focalPx?.toInt()}, nominal ${nominal?.focalPx?.toInt()}, main ${main?.focalPx?.toInt()}${if (reported == null) ", active lens unknown: ${whyNoActiveLens(result, active, focalMm)}" else ""}")
        }
        val optical = result[CaptureResult.LENS_OPTICAL_STABILIZATION_MODE]
        return FrameView(
            startNanos = start,
            exposureNanos = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L,
            skewNanos = result[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW] ?: 0L,
            focalPx = view.focalPx,
            firstRow = view.firstRow,
            rowSpan = view.rowSpan,
            zoom = zoom ?: 0f,
            lens = active,
            lensStill = optical != CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
            report = FrameView.Report(
                reported?.focalPx ?: 0.0, nominal?.focalPx ?: 0.0, main?.focalPx ?: 0.0, picked.source,
                focalMm, optical, result[CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE],
                request[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE], request[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE],
                result[CaptureResult.SENSOR_SENSITIVITY], result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST],
            ),
            unsteadied = result[CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE] == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF &&
                (optical == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF || lens(active ?: cameraId)?.optical == false),
        )
    }

    private var lastSource: FocalChoice.Source? = null

    private fun whyNoActiveLens(result: TotalCaptureResult, id: String?, focalMm: Float?): String = when {
        id == null -> "no active lens id"
        Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM -> "before Android 15"
        result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION] == null -> "its crop isn't reported"
        focalMm == null -> "no focal length reported"
        lens(id) == null -> "no description of lens $id"
        else -> "its data makes no sense"
    }

    /** The lenses and what they say about themselves, for the debug recording. */
    fun describe(): List<String> {
        val ids = try {
            listOf(cameraId) + manager.getCameraCharacteristics(cameraId).physicalCameraIds
        } catch (e: Exception) {
            listOf(cameraId)
        }
        return ids.map { id ->
            lens(id)?.let { "lens $id focalMm ${it.focalMm} sensorWidthMm ${it.sensorWidthMm} pixelWidth ${it.pixelWidth} active ${it.active.width()}x${it.active.height()}" } ?: "lens $id unknown"
        } + try {
            val keys = manager.getCameraCharacteristics(cameraId).availableCaptureResultKeys.map { it.name }
            "reports crop of the active lens: ${"android.logicalMultiCamera.activePhysicalSensorCropRegion" in keys}, optical samples: ${"android.statistics.oisSamples" in keys}"
        } catch (e: Exception) {
            "result keys unknown"
        }
    }

    private fun onActiveLens(result: TotalCaptureResult, id: String?, focalMm: Float?, long: Int, short: Int): LensView.Result? {
        if (id == null || focalMm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        val crop = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION] ?: return null
        val lens = lens(id) ?: return null
        return LensView.of(
            focalMm, lens.sensorWidthMm, lens.pixelWidth, lens.active.height(),
            crop.width().toDouble(), crop.height().toDouble(), crop.top.toDouble(), long, short,
        )
    }

    private fun onMainLens(zoom: Float, long: Int, short: Int): LensView.Result? {
        val lens = mainLens ?: return null
        val w = lens.active.width() / zoom.toDouble()
        val h = lens.active.height() / zoom.toDouble()
        return LensView.of(
            lens.focalMm ?: return null, lens.sensorWidthMm, lens.pixelWidth, lens.active.height(),
            w, h, (lens.active.height() - h) / 2, long, short,
        )
    }

    private companion object { const val TAG = "AppStabilizer" }
}
