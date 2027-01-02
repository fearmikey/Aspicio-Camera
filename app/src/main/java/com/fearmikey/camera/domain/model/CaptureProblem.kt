package com.fearmikey.camera.domain.model

/** Why a recording, an Astro session or a panorama ended without what was asked for. The UI has the words (Labels.kt). */
enum class CaptureProblem {
    NO_CAMERA,
    /** Argument: Android's error code. */
    CAMERA_NOT_OPENED,
    SLOW_MOTION_FRONT,
    SLOW_MOTION_UNSUPPORTED,
    VIDEO_NOT_CREATED,
    /** The camera sent no picture at all. */
    VIDEO_EMPTY,
    VIDEO_TOO_SHORT,
    VIDEO_NOT_SAVED,
    /** A recording reached [SdCard.videoSizeLimit] and stopped by itself; it is saved. */
    VIDEO_SIZE_LIMIT,
    /** Argument: CameraX's error code. */
    RECORDING_FAILED,
    ASTRO_CAMERA_TAKEN,
    /** Argument: Android's error code. */
    ASTRO_CAMERA_ERROR,
    ASTRO_FORMATS_REFUSED,
    ASTRO_LONG_EXPOSURE_REFUSED,
    /** Arguments: how many in a row, Android's reason code. */
    ASTRO_FRAMES_FAILED,
    /** Argument: the frame's number. */
    ASTRO_FRAME_MISSING,
    /** Argument: the frame's number. */
    ASTRO_FRAME_NOT_SAVED,
    /** Fewer than two overlapping keyframes. */
    PANORAMA_TOO_SHORT,
}

/** A [problem] the user is told about, in the app's language. Its message is for the log. */
class CaptureProblemException(val problem: CaptureProblem, vararg args: Int, cause: Throwable? = null) :
    Exception((listOf(problem) + args.toList()).joinToString(" "), cause) {
    val args: List<Int> = args.toList()
}
