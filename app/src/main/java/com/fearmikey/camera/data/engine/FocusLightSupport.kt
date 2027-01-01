package com.fearmikey.camera.data.engine

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log

/** Whether Settings offers the focus light: a rear camera needs both a light and autofocus on a tapped spot. */
object FocusLightSupport {
    private const val TAG = "FocusLightSupport"

    fun onThisPhone(context: Context): Boolean = try {
        val manager = context.getSystemService(CameraManager::class.java)
        manager.cameraIdList.any { supports(manager.getCameraCharacteristics(it)) }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read the cameras: ${e.message}")
        false
    }

    private fun supports(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK &&
            chars[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true &&
            (chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0) > 0
}
