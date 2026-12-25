package com.fearmikey.camera.data.engine

import android.hardware.camera2.CaptureResult
import com.fearmikey.camera.domain.model.NightExposure

/**
 * Follows auto-exposure over the frames of one stream. In the dark it never reports converged: it
 * sits at its longest exposure and highest gain, so values that have stopped moving count as
 * settled too ([NightExposure.isPinned]: not before it has started, though). One thread.
 */
internal class AeSettling {
    private var last: NightExposure.Metered? = null

    /** Frames in a row with the same exposure, ISO and boost. */
    private var unchanged = 0
    private var moved = false
    private var results = 0

    /** Exposure of the newest frame; null when the camera doesn't report it. */
    val metered: NightExposure.Metered? get() = last

    val pinned: Boolean get() = NightExposure.isPinned(unchanged, moved, results)

    /** Auto-exposure itself says that the newest frame is as bright as it should be. */
    var converged = false
        private set

    fun update(result: CaptureResult) {
        val ae = result[CaptureResult.CONTROL_AE_STATE]
        converged = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
        val exposure = result[CaptureResult.SENSOR_EXPOSURE_TIME]
        val iso = result[CaptureResult.SENSOR_SENSITIVITY]
        val now = if (exposure == null || iso == null) {
            null
        } else {
            NightExposure.Metered(exposure, iso, result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST])
        }
        results++
        val same = now == last
        if (!same && results > 1) moved = true
        unchanged = if (same) unchanged + 1 else 0
        last = now
    }

    /** The exposure once it has settled, null before. */
    fun settled(result: CaptureResult): NightExposure.Metered? {
        update(result)
        val done = converged || result[CaptureResult.CONTROL_AE_STATE] == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || pinned
        return if (done) last else null
    }
}
