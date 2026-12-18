package com.fearmikey.camera.data.engine.gesture

import androidx.compose.ui.geometry.Rect

/**
 * One analyzed frame's palm-timer result. Boxes are normalized to the portrait viewfinder frame
 * of the analysis image, [frameWidth] x [frameHeight] (0 = unknown); [timeNs] is when that frame
 * was handed to the analyzer (System.nanoTime), so the HUD can place the boxes in time.
 */
data class GestureResult(
    val handBoundingBox: Rect?,
    val faceBoundingBox: Rect?,
    val isTriggered: Boolean,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val timeNs: Long = System.nanoTime(),
)
