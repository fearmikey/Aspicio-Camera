package com.fearmikey.camera.domain.model

/**
 * Which cameras the phone has right now. Some have only one, a broken camera can drop out, and
 * one can turn up late, so this is asked again with every bind and on returning to the app, and
 * never stored. Pure Kotlin, unit-tested in CameraFacingsTest.
 */
data class CameraFacings(val rear: Boolean, val front: Boolean) {

    /** There is another camera to flip to. */
    val canFlip: Boolean get() = rear && front

    /** The side to open when [front] is wanted: the other one if only that exists. */
    fun usableFront(front: Boolean): Boolean = when {
        front && !this.front && rear -> false
        !front && !rear && this.front -> true
        else -> front
    }
}
