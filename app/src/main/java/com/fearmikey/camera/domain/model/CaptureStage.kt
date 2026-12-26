package com.fearmikey.camera.domain.model

/** What a running multi-frame capture is doing (CaptureEngine.setOnCaptureStageListener). */
enum class CapturePhase {
    /** The camera is opening and metering; the burst is not planned yet. */
    METERING,
    /** Frames are being exposed: keep the phone still. The capture can be finished early. */
    EXPOSING,
    /** All frames are in; they are being merged and saved. */
    PROCESSING,
    /** Debug builds with "Save Night test data" on: the photo's frames are in, the test pictures follow (NightTestSeries). */
    TEST_SERIES;

    /** The photo's frames are all exposed. */
    val exposed: Boolean get() = this == PROCESSING || this == TEST_SERIES
}

/**
 * @param remainingMs estimated time until the last frame of the burst, counted from [atNs]: in
 * [CapturePhase.METERING] with everything that still comes before the burst (NightHoldEstimate).
 * 0 = no estimate (Long exposure while it meters).
 * @param atNs when this was known (System.nanoTime, the clock of the display's frames), so a report
 * that reaches the UI late is not taken for a longer capture.
 * @param floorMs what is left once the current step is over: a step that takes longer than expected
 * doesn't use up the time of the ones after it.
 */
data class CaptureStage(
    val phase: CapturePhase,
    val remainingMs: Long = 0L,
    val atNs: Long = 0L,
    val floorMs: Long = 0L,
) {
    /** Estimated time left at [nowNs]. The longer a step is overdue, the longer it is taken to need still. */
    fun leftMs(nowNs: Long): Float {
        val left = remainingMs - (nowNs - atNs).coerceAtLeast(0L) / 1e6f
        return if (left >= floorMs) left else floorMs + (floorMs - left) * OVERDUE
    }

    private companion object {
        const val OVERDUE = 0.5f
    }
}
