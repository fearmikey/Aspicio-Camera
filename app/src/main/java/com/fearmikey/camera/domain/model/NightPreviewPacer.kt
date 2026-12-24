package com.fearmikey.camera.domain.model

/**
 * When a Night burst renders the merge so far for the viewfinder. That happens on the thread that
 * merges the frames, and the camera waits for it once its few buffers are full: on a slow phone a
 * picture after every frame would make the user hold still for longer. So a preview is free while
 * it fits between two frames, and what it takes beyond that may add [MAX_DELAY] to the burst.
 * [frameMs]: time between two frames of the burst. Not thread-safe. Pure Kotlin, unit-tested.
 */
class NightPreviewPacer(private val frameMs: Long) {
    /** Previews rendered so far. */
    var count = 0
        private set

    /** Longest preview so far. */
    var slowestMs = 0L
        private set

    /** Time the previews added to the burst, as far as known. */
    var delayMs = 0L
        private set

    private var lastMs = 0L
    private var tooSlow = false

    /**
     * After a frame was merged in [mergeMs], [elapsedMs] into the burst. The first preview always
     * comes, unless merging alone already takes [SLOW_MERGE_MS]: the held frame stays then.
     */
    fun wants(mergeMs: Long, elapsedMs: Long): Boolean {
        if (mergeMs >= SLOW_MERGE_MS) tooSlow = true
        return !tooSlow && (count == 0 || delayMs + delay(lastMs, mergeMs) <= elapsedMs * MAX_DELAY)
    }

    /** A preview took [previewMs], after a frame merged in [mergeMs]. */
    fun rendered(previewMs: Long, mergeMs: Long) {
        count++
        lastMs = previewMs
        slowestMs = maxOf(slowestMs, previewMs)
        delayMs += delay(previewMs, mergeMs)
    }

    private fun delay(previewMs: Long, mergeMs: Long): Long =
        (previewMs - (frameMs - mergeMs).coerceAtLeast(0L)).coerceAtLeast(0L)

    companion object {
        /** Share of the burst's time the previews may add. */
        const val MAX_DELAY = 0.08

        /** The first preview follows the merge of the first three frames at once: about 0.5 s each. */
        const val SLOW_MERGE_MS = 1500L
    }
}
