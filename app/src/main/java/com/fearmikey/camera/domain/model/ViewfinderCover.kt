package com.fearmikey.camera.domain.model

/**
 * The still picture that covers the viewfinder while CameraX is not streaming (CameraPreview):
 * the blurred one of an ordinary transition, or the one a Night-type capture shows until its merge
 * has a picture. A Night capture is known by its number, so a frame held for one capture is never
 * taken for the next one's. Pure Kotlin, unit-tested.
 */
object ViewfinderCover {
    /**
     * A held frame. [capture]: the Night capture it was taken for, null for an ordinary transition.
     * [sharp]: it is the viewfinder at the moment of that capture's press; otherwise it is older
     * and only shown blurred.
     */
    data class Held(val capture: Int?, val sharp: Boolean)

    enum class Grab {
        /** Leave the held frame (or none) as it is. */
        KEEP,

        /** Take the running viewfinder's picture for the capture. */
        SHARP,

        /** Nothing newer exists: hold a blurred copy of what there is. */
        SOFT,
    }

    /**
     * While [capture] runs (null: none). Pressed again before CameraX streams, there is no picture
     * from that moment, so the capture gets a soft one instead of the last capture's.
     */
    fun onCapture(capture: Int?, streaming: Boolean, held: Held?): Grab = when {
        capture == null -> Grab.KEEP
        streaming -> if (held == Held(capture, sharp = true)) Grab.KEEP else Grab.SHARP
        held?.capture == capture -> Grab.KEEP
        else -> Grab.SOFT
    }

    /** CameraX stopped streaming ([wasStreaming]: it did until now, so the view holds a new picture). */
    fun onStreamStopped(capture: Int?, wasStreaming: Boolean, held: Held?): Grab = when {
        capture != null -> onCapture(capture, wasStreaming, held)
        held == null -> Grab.SOFT
        else -> Grab.KEEP
    }

    /** Fully opaque; otherwise it fades out over the running viewfinder. */
    fun opaque(capture: Int?, streaming: Boolean, held: Held?): Boolean =
        !streaming || (capture != null && held?.capture == capture)

    /** Drawn unblurred: only the running capture's own picture. */
    fun sharp(capture: Int?, held: Held?): Boolean = capture != null && held == Held(capture, sharp = true)

    /**
     * Drawn over the live view of Camera2: only for a Night capture and the transition after it,
     * where that view shows raw frames. Never over a recording. [upright]: the merge so far fits
     * the display's rotation.
     */
    fun aboveLiveView(capture: Int?, held: Held?, recording: Boolean, upright: Boolean): Boolean =
        upright && !recording && (capture != null || held?.capture != null)

    /**
     * What a held frame becomes when a recording starts before CameraX streamed again: an ordinary
     * one, which stays under the live view from then on.
     */
    fun forRecording(held: Held): Held = Held(capture = null, sharp = false)
}
