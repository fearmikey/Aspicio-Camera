package com.fearmikey.camera.data.engine.analysis

import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.ViewfinderMapping

/**
 * Faces from the camera's own face detection in one preview capture result (see
 * com.fearmikey.camera.data.engine.SensorFaceDetection), largest first, normalized within the
 * result's crop region in the sensor's orientation; [ViewfinderMapping.cropToView] puts them on
 * the viewfinder. [geometry] also maps the analyzers' boxes ([ViewfinderMapping.analysisToView]).
 * [supported] is false when the camera has no face detection (then [faces] is always empty and
 * the analyzers' face boxes are drawn). [timeNs]: when the frame was taken (System.nanoTime).
 */
class SensorFaces(
    val faces: List<NormRect>,
    val geometry: ViewfinderMapping.Geometry?,
    val supported: Boolean,
    val timeNs: Long,
) {
    companion object {
        val EMPTY = SensorFaces(emptyList(), null, false, 0L)
    }
}
