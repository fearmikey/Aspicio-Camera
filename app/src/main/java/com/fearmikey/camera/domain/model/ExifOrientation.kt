package com.fearmikey.camera.domain.model

/**
 * The EXIF orientation of a picture that has to be turned [degreesClockwise] (0/90/180/270) and
 * then, for [mirrored], flipped left to right to look upright.
 */
fun exifOrientation(degreesClockwise: Int, mirrored: Boolean = false): Int = when (Math.floorMod(degreesClockwise, 360)) {
    90 -> if (mirrored) 5 else 6
    180 -> if (mirrored) 4 else 3
    270 -> if (mirrored) 7 else 8
    else -> if (mirrored) 2 else 1
}
