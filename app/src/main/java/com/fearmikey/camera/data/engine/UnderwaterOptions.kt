package com.fearmikey.camera.data.engine

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import com.fearmikey.camera.domain.model.KelvinWhiteBalance
import com.fearmikey.camera.domain.model.UnderwaterColor
import java.util.Locale

/**
 * Underwater mode's camera side (see [UnderwaterColor]): whether a camera can take the
 * underwater white balance in its own color pipeline, and the request options for it. Used by
 * CameraXProvider (live Camera2Interop options, so the viewfinder, photos and video all get it)
 * and Camera2Provider (every request it builds, applyCommon).
 */
object UnderwaterOptions {

    /**
     * What a camera does with Underwater mode: [whiteBalance] set = in the camera; null = the
     * app's fallback (photos corrected after saving, a tinted viewfinder, video as shot), and
     * [reason] says why (for the log).
     */
    class Choice(val whiteBalance: KelvinWhiteBalance.Result?, val reason: String) {
        val inCamera: Boolean get() = whiteBalance != null
    }

    private val cache = HashMap<String, Choice>()

    /** The choice for camera [id] ([chars] its characteristics), computed once per camera. */
    @Synchronized
    fun forCamera(id: String, chars: CameraCharacteristics): Choice = cache.getOrPut(id) { choose(chars) }

    private fun choose(chars: CameraCharacteristics): Choice {
        val caps = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING !in caps) {
            return Choice(null, "no MANUAL_POST_PROCESSING")
        }
        if (chars[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) != true) {
            return Choice(null, "AWB can't be turned off")
        }
        val (cal1, cal2) = calibrations(chars) ?: return Choice(null, "no color calibration data")
        val wb = UnderwaterColor.cameraWhiteBalance(cal1, cal2) ?: return Choice(null, "unusable color calibration")
        return Choice(wb, String.format(Locale.US, "gains R %.2f G %.2f B %.2f", wb.gains[0], wb.gains[1], wb.gains[2]))
    }

    private fun calibrations(chars: CameraCharacteristics): Pair<KelvinWhiteBalance.Calibration, KelvinWhiteBalance.Calibration?>? = try {
        fun ColorSpaceTransform.toArray() = DoubleArray(9) { i -> getElement(i % 3, i / 3).toDouble() }
        val k1 = chars[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1]?.let { KelvinWhiteBalance.illuminantKelvin(it) }
        val cm1 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM1]
        if (k1 == null || cm1 == null) {
            null
        } else {
            val cal1 = KelvinWhiteBalance.Calibration(
                k1, cm1.toArray(),
                chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX1]?.toArray(),
                chars[CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1]?.toArray(),
            )
            val k2 = chars[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2]?.toInt()?.let { KelvinWhiteBalance.illuminantKelvin(it) }
            val cm2 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM2]
            val cal2 = if (k2 != null && cm2 != null) {
                KelvinWhiteBalance.Calibration(
                    k2, cm2.toArray(),
                    chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX2]?.toArray(),
                    chars[CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2]?.toArray(),
                )
            } else null
            cal1 to cal2
        }
    } catch (e: Exception) {
        null
    }

    /** The request options for [wb]: AWB off, the transform-matrix color pipeline, its gains and transform. */
    fun options(wb: KelvinWhiteBalance.Result): List<Pair<CaptureRequest.Key<Any>, Any>> {
        val g = wb.gains
        @Suppress("UNCHECKED_CAST")
        return listOf(
            CaptureRequest.CONTROL_AWB_MODE to CameraMetadata.CONTROL_AWB_MODE_OFF,
            CaptureRequest.COLOR_CORRECTION_MODE to CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
            CaptureRequest.COLOR_CORRECTION_GAINS to RggbChannelVector(g[0].toFloat(), g[1].toFloat(), g[1].toFloat(), g[2].toFloat()),
            CaptureRequest.COLOR_CORRECTION_TRANSFORM to ColorSpaceTransform(UnderwaterColor.toRationals(wb.transform)),
        ).map { (k, v) -> (k as CaptureRequest.Key<Any>) to v }
    }

    /** Sets [wb]'s options on a Camera2 request. */
    fun apply(builder: CaptureRequest.Builder, wb: KelvinWhiteBalance.Result) {
        for ((key, value) in options(wb)) builder.set(key, value)
    }
}
