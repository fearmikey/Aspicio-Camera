package com.fearmikey.camera.data.engine

import android.hardware.camera2.CaptureResult
import com.fearmikey.camera.domain.model.NightFocus

/** Reads [NightFocus.Reading]s from capture results (viewfinder and metering alike). */
object NightFocusReader {
    fun read(result: CaptureResult): NightFocus.Reading = NightFocus.Reading(
        distance = result[CaptureResult.LENS_FOCUS_DISTANCE],
        state = when (result[CaptureResult.CONTROL_AF_STATE]) {
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED, CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> NightFocus.State.FOCUSED
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN, CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> NightFocus.State.SEARCHING
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED, CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> NightFocus.State.FAILED
            else -> NightFocus.State.UNKNOWN
        },
        lens = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID],
        zoom = result[CaptureResult.CONTROL_ZOOM_RATIO] ?: 1f,
    )
}
