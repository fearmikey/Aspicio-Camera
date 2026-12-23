package com.fearmikey.camera.domain.model

/** What to tell the user when a recording ended without a file. */
object EmptyRecording {
    /** Even a slow camera delivers a frame in this time. */
    private const val LONG_ENOUGH_MS = 1_000L

    /** [recordedMs]: from start to stop. [frames]: how many the camera delivered meanwhile. */
    fun message(recordedMs: Long, frames: Long): String =
        if (frames == 0L && recordedMs >= LONG_ENOUGH_MS) "No video saved: the camera sent no picture" else "Video too short"
}
