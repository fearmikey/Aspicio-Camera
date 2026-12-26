package com.fearmikey.camera.domain.model

import kotlin.math.abs

/**
 * Lets the camera's faces through only once a second detector has seen a face there too. A Pixel's own face
 * detection reports a dark doorway, a lamp or nothing at all in a black room as faces for seconds on end, so
 * waiting doesn't tell them apart; FaceLocator rejected all of those and accepts most real faces.
 *
 * A confirmed face stays confirmed while the camera follows it: FaceLocator needs both eyes, and a face that
 * turns aside is still one. All boxes in one normalized frame. One thread. Unit-tested.
 */
class FaceConfirmation(private val keepNs: Long = KEEP_NS) {
    private class Seen(var box: NormRect, var timeNs: Long)

    /** Faces the second detector found lately. */
    private var found: List<Seen> = emptyList()

    /** Confirmed faces the camera still reports. */
    private val followed = ArrayList<Seen>()

    /** The second detector's faces in a frame taken at [timeNs]. */
    fun confirm(faces: List<NormRect>, timeNs: Long) {
        if (faces.isNotEmpty()) found = faces.map { Seen(it, timeNs) }
    }

    /** Which of the camera's [faces] at [timeNs] are confirmed, in their order. */
    fun filter(faces: List<NormRect>, timeNs: Long): List<NormRect> {
        followed.removeAll { timeNs - it.timeNs > keepNs }
        return faces.filter { face ->
            val known = followed.firstOrNull { same(it.box, face) }
            when {
                known != null -> { known.box = face; known.timeNs = timeNs; true }
                found.any { timeNs - it.timeNs <= keepNs && same(it.box, face) } -> followed.add(Seen(face, timeNs))
                else -> false
            }
        }
    }

    fun clear() {
        found = emptyList()
        followed.clear()
    }

    companion object {
        /** A face may be missed this long and is still the same one. */
        const val KEEP_NS = 700_000_000L

        /** The same face, a moment later or from another detector: near, and about as large. */
        fun same(a: NormRect, b: NormRect): Boolean {
            val width = maxOf(a.width, b.width)
            val height = maxOf(a.height, b.height)
            return abs(a.centerX - b.centerX) < 0.6f * width && abs(a.centerY - b.centerY) < 0.6f * height &&
                minOf(a.width, b.width) > 0.4f * width
        }
    }
}
