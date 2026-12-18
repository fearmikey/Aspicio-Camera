package com.fearmikey.camera.data.engine

import android.content.Context
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.model.PhotoColor

/**
 * What the camera offers for Ultra HDR (JPEG_R) and Rich color (Display P3), read from Camera2
 * characteristics (see [PhotoColor]). Settings shows it; Camera2Provider picks session color spaces.
 */
object PhotoColorSupport {
    private const val TAG = "PhotoColorSupport"

    data class Support(val ultraHdr: Boolean, val richColor: Boolean)

    /** Image formats the camera can deliver in Display P3 (empty before Android 14). */
    fun displayP3Formats(chars: CameraCharacteristics): Set<Int> {
        if (Build.VERSION.SDK_INT < PhotoColor.MIN_SDK) return emptySet()
        return chars[CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES]
            ?.getSupportedImageFormatsForColorSpace(ColorSpace.Named.DISPLAY_P3)
            ?: emptySet()
    }

    /** The camera lists JPEG_R (Ultra HDR) stream sizes. */
    fun hasJpegR(chars: CameraCharacteristics): Boolean {
        if (Build.VERSION.SDK_INT < PhotoColor.MIN_SDK) return false
        val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return false
        return runCatching { map.getOutputSizes(ImageFormat.JPEG_R)?.isNotEmpty() == true }.getOrDefault(false)
    }

    /** The back camera's support (the main photo camera); both false when it can't be read. */
    fun query(context: Context): Support = try {
        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull()
        if (id == null) {
            Support(ultraHdr = false, richColor = false)
        } else {
            val chars = manager.getCameraCharacteristics(id)
            val p3 = displayP3Formats(chars)
            Support(
                ultraHdr = hasJpegR(chars),
                richColor = PhotoColor.FORMAT_JPEG in p3 || PhotoColor.FORMAT_YUV_420_888 in p3,
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read the camera's photo formats", e)
        Support(ultraHdr = false, richColor = false)
    }
}
