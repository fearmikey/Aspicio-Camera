package com.fearmikey.camera.domain.model

import kotlin.math.max

/**
 * Maps boxes from the camera's coordinate systems onto the viewfinder (pure math, unit tested).
 *
 * The chain, as the camera and CameraX's PreviewView (FILL_CENTER, no ViewPort) build the picture:
 *  1. Sensor coordinates (the camera's own face detection reports faces in active-array pixels)
 *     -> normalized within the crop region of that capture result (SCALER_CROP_REGION; the
 *     whole active array when zoom goes through CONTROL_ZOOM_RATIO, whose face coordinates are
 *     already relative to the zoomed field of view).
 *  2. Every output stream is the crop region center-cropped to the stream's aspect ratio
 *     (Camera2's rule), so the preview and the analysis stream show different parts of it when
 *     their aspect ratios differ (4:3 analysis vs a 16:9 preview).
 *  3. The stream is turned clockwise by the sensor orientation to stand upright on the
 *     portrait-locked UI, and mirrored for the front camera.
 *  4. PreviewView scales it to fill the view and crops the overflow evenly (FILL_CENTER).
 *  5. Zoom past the camera's maximum ([ExtendedZoom]) scales the viewfinder around its center.
 *
 * All rects are [NormRect]s; the result is normalized to the view (0..1, may run past the edges).
 */
object ViewfinderMapping {

    /**
     * What a capture session's geometry is, from the camera characteristics and the bound preview.
     *
     * @param cropWidth crop region width (active-array pixels; only the aspect ratio matters)
     * @param previewWidth preview buffer size in the sensor's orientation (long side along the
     *   sensor's long side)
     * @param sensorOrientation clockwise degrees that turn the sensor image upright (0/90/180/270)
     * @param front front camera (the viewfinder is mirrored)
     */
    data class Geometry(
        val cropWidth: Int,
        val cropHeight: Int,
        val previewWidth: Int,
        val previewHeight: Int,
        val sensorOrientation: Int,
        val front: Boolean,
    )

    /** Active-array rect -> normalized within [crop] (same pixel space). */
    fun sensorToCrop(
        left: Int, top: Int, right: Int, bottom: Int,
        cropLeft: Int, cropTop: Int, cropRight: Int, cropBottom: Int,
    ): NormRect {
        val w = (cropRight - cropLeft).coerceAtLeast(1).toFloat()
        val h = (cropBottom - cropTop).coerceAtLeast(1).toFloat()
        return NormRect((left - cropLeft) / w, (top - cropTop) / h, (right - cropLeft) / w, (bottom - cropTop) / h)
    }

    /**
     * The part of the crop region (normalized) a stream of [streamW] x [streamH] (same
     * orientation as the crop region) shows: centered, the stream's aspect ratio.
     */
    fun streamArea(cropW: Int, cropH: Int, streamW: Int, streamH: Int): NormRect {
        val cropAspect = cropW.toFloat() / cropH
        val streamAspect = streamW.toFloat() / streamH
        return if (streamAspect < cropAspect) {
            val w = streamAspect / cropAspect
            NormRect((1 - w) / 2, 0f, (1 + w) / 2, 1f)
        } else {
            val h = cropAspect / streamAspect
            NormRect(0f, (1 - h) / 2, 1f, (1 + h) / 2)
        }
    }

    /** Crop-region normalized -> normalized within the stream covering [area] of it. */
    fun cropToStream(r: NormRect, area: NormRect): NormRect = NormRect(
        (r.left - area.left) / area.width, (r.top - area.top) / area.height,
        (r.right - area.left) / area.width, (r.bottom - area.top) / area.height,
    )

    /** Stream normalized -> crop-region normalized (inverse of [cropToStream]). */
    fun streamToCrop(r: NormRect, area: NormRect): NormRect = NormRect(
        area.left + r.left * area.width, area.top + r.top * area.height,
        area.left + r.right * area.width, area.top + r.bottom * area.height,
    )

    /** Turns a normalized rect clockwise by a multiple of 90 degrees within the unit square. */
    fun rotate(r: NormRect, degreesCw: Int): NormRect = when (((degreesCw % 360) + 360) % 360) {
        90 -> NormRect(1f - r.bottom, r.left, 1f - r.top, r.right)
        180 -> NormRect(1f - r.right, 1f - r.bottom, 1f - r.left, 1f - r.top)
        270 -> NormRect(r.top, 1f - r.right, r.bottom, 1f - r.left)
        else -> r
    }

    fun mirror(r: NormRect): NormRect = NormRect(1f - r.right, r.top, 1f - r.left, r.bottom)

    /**
     * Upright stream normalized -> view normalized, for a stream of upright size
     * [streamW] x [streamH] shown FILL_CENTER in a [viewW] x [viewH] view, then [extendedZoom].
     */
    fun streamToView(r: NormRect, streamW: Int, streamH: Int, viewW: Float, viewH: Float, extendedZoom: Float = 1f): NormRect {
        val scale = max(viewW / streamW, viewH / streamH)
        val shownW = streamW * scale / viewW // > 1: the stream overflows the view horizontally
        val shownH = streamH * scale / viewH
        fun x(v: Float) = zoom(0.5f + (v - 0.5f) * shownW, extendedZoom)
        fun y(v: Float) = zoom(0.5f + (v - 0.5f) * shownH, extendedZoom)
        return NormRect(x(r.left), y(r.top), x(r.right), y(r.bottom))
    }

    private fun zoom(v: Float, extendedZoom: Float) = if (extendedZoom <= 1f) v else 0.5f + (v - 0.5f) * extendedZoom

    /** Preview buffer size turned upright (width, height). */
    fun uprightPreview(g: Geometry): Pair<Int, Int> =
        if (g.sensorOrientation % 180 == 0) g.previewWidth to g.previewHeight else g.previewHeight to g.previewWidth

    /** A crop-region normalized rect (the camera's face detection, step 1 done) -> view normalized. */
    fun cropToView(r: NormRect, g: Geometry, viewW: Float, viewH: Float, extendedZoom: Float = 1f): NormRect {
        val area = streamArea(g.cropWidth, g.cropHeight, g.previewWidth, g.previewHeight)
        var p = rotate(cropToStream(r, area), g.sensorOrientation)
        if (g.front) p = mirror(p)
        val (w, h) = uprightPreview(g)
        return sorted(streamToView(p, w, h, viewW, viewH, extendedZoom))
    }

    /**
     * A rect normalized in an upright analysis frame of [frameW] x [frameH] (as the analyzers
     * report: turned by the sensor orientation, not mirrored) -> view normalized. The analysis
     * stream and the preview are both center crops of the same crop region.
     */
    fun analysisToView(
        r: NormRect, frameW: Int, frameH: Int, g: Geometry, viewW: Float, viewH: Float, extendedZoom: Float = 1f,
    ): NormRect {
        // Analysis buffer size in the sensor's orientation.
        val (bufW, bufH) = if (g.sensorOrientation % 180 == 0) frameW to frameH else frameH to frameW
        val inSensor = rotate(r, 360 - g.sensorOrientation)
        val crop = streamToCrop(inSensor, streamArea(g.cropWidth, g.cropHeight, bufW, bufH))
        return cropToView(crop, g, viewW, viewH, extendedZoom)
    }

    /**
     * Fallback without session geometry: the upright analysis frame shown FILL_CENTER in the
     * view (right when the preview has the analysis frame's aspect ratio).
     */
    fun analysisToViewApprox(
        r: NormRect, frameW: Int, frameH: Int, front: Boolean, viewW: Float, viewH: Float, extendedZoom: Float = 1f,
    ): NormRect {
        val p = if (front) mirror(r) else r
        if (frameW <= 0 || frameH <= 0) return sorted(streamToView(p, 1, 1, 1f, 1f, extendedZoom))
        return sorted(streamToView(p, frameW, frameH, viewW, viewH, extendedZoom))
    }

    private fun sorted(r: NormRect) = NormRect(
        minOf(r.left, r.right), minOf(r.top, r.bottom), maxOf(r.left, r.right), maxOf(r.top, r.bottom),
    )
}

/**
 * How a face box from the camera's own face detection is drawn. Camera face rectangles are tight:
 * on a Pixel (front camera, checked on a phone screenshot) the rectangle spans from just above the
 * eyes to just below the mouth and about half the visible face width. The viewfinder brackets the
 * whole face, hairline to chin, like an iPhone: [DRAW_WIDTH] x the width, [DRAW_HEIGHT] x the
 * height, the center moved toward the top of the head by [DRAW_UP_SHIFT] of the drawn height
 * (forehead). "Up" is the person's up on the screen: the UI is portrait-locked, so with the phone
 * held sideways the head points sideways in the view (CameraViewModel.orientationState, the same
 * angle the icons turn by: 0, 90 = head toward the view's right, 180, 270 = toward its left).
 */
object FaceBoxShape {
    const val DRAW_WIDTH = 1.45f
    const val DRAW_HEIGHT = 1.6f
    const val DRAW_UP_SHIFT = 0.10f

    /** [face] normalized in a [viewW] x [viewH] view -> the drawn whole-face box (normalized). */
    fun drawnFace(face: NormRect, viewW: Float, viewH: Float, up: Int): NormRect {
        val o = ((up % 360) + 360) % 360
        val sideways = o == 90 || o == 270
        // Pixel sizes along the face's own width and height axes.
        val faceW = (if (sideways) face.height * viewH else face.width * viewW) * DRAW_WIDTH
        val faceH = (if (sideways) face.width * viewW else face.height * viewH) * DRAW_HEIGHT
        val shift = DRAW_UP_SHIFT * faceH
        var cx = face.centerX * viewW
        var cy = face.centerY * viewH
        when (o) {
            90 -> cx += shift
            180 -> cy += shift
            270 -> cx -= shift
            else -> cy -= shift
        }
        val halfX = (if (sideways) faceH else faceW) / 2
        val halfY = (if (sideways) faceW else faceH) / 2
        return NormRect((cx - halfX) / viewW, (cy - halfY) / viewH, (cx + halfX) / viewW, (cy + halfY) / viewH)
    }
}
