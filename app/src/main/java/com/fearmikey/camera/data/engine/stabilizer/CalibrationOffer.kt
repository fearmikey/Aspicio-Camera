package com.fearmikey.camera.data.engine.stabilizer

import android.app.ActivityManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import com.fearmikey.camera.domain.stabilizer.AppStabilizerBudget
import com.fearmikey.camera.domain.stabilizer.AppStabilizerPolicy

/** Whether to suggest the guided calibration on this phone: only where it can make a difference. Opens no camera. */
object CalibrationOffer {
    /** Everything but the speed ([AppStabilizerCheck.speed]), which takes a moment to measure. */
    fun possible(context: Context): Boolean = try {
        val manager = context.getSystemService(CameraManager::class.java)
        val back = manager.cameraIdList.map(manager::getCameraCharacteristics)
            .firstOrNull { it[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK }
        val activities = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also(activities::getMemoryInfo)
        back != null && AppStabilizerPolicy.refusal(
            AppStabilizerPolicy.Device(
                gyro = GyroSource.available(context),
                sharedClock = back[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                opticalModes = back[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION],
                gyroOffsetKnown = true,
            )
        ) == null && AppStabilizerBudget.lookAhead(activities.isLowRamDevice, memory.availMem, memory.threshold, 1920, 1080) != null
    } catch (e: Exception) {
        false
    }

    /**
     * A phone whose model was measured beforehand gains nothing it could notice: it isn't asked for the effort, unless that
     * value turned out wrong. Debuggable builds always offer it, to compare.
     */
    fun useful(context: Context): Boolean =
        ClipTrace.enabled(context) || GyroDelays.guidedMs(context) != null || GyroDelays.lateNanos(context) == null

    fun fastEnough(context: Context, speed: AppStabilizerBudget.Speed): Boolean =
        speed is AppStabilizerBudget.Speed.Enough || AppStabilizerCheck.forced(context)

    /** For the setting's row: null = not done. The value itself only in debuggable builds. */
    fun done(context: Context): String? = GyroDelays.guidedMs(context)?.let {
        if (ClipTrace.enabled(context)) "Done, %.1f ms".format(java.util.Locale.getDefault(), it) else "Done"
    }
}
