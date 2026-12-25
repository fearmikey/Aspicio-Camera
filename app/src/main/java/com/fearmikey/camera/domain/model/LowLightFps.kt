package com.fearmikey.camera.domain.model

/**
 * Optimize FPS (Settings > Video): Video set to 60 fps drops to 30 fps while the scene is dark,
 * so each frame can expose twice as long (brighter, less noisy), and goes back to 60 once there
 * is light again. Free of Android types (LowLightFpsTest); CameraXProvider feeds it the
 * viewfinder's capture results and applies [effectiveFps] as the AE target fps range.
 *
 * Darkness is the exposure "cost" in ISO-seconds (exposure time x ISO x post-RAW boost), which
 * stays about the same for a scene whatever frame rate AE runs at, so the same numbers work at
 * 60 and at 30 fps. Hysteresis plus a run of agreeing evaluations keeps it from flipping back
 * and forth: it drops quickly ([ENTER_RUNS]) and recovers slowly ([EXIT_RUNS]).
 */
class LowLightFps {

    /** True while Video runs at 30 fps instead of the 60 that was set (read from any thread). */
    @Volatile
    var throttled: Boolean = false
        private set

    private var pending = 0

    /** Forget the state (new bind, setting changed, left Video). */
    fun reset() {
        throttled = false
        pending = 0
    }

    /**
     * Feeds one evaluation (exposure in ns, ISO, post-RAW boost in percent, 100 = none).
     * Returns true when [throttled] changed.
     */
    fun update(exposureNs: Long, iso: Int, boostPercent: Int = 100): Boolean {
        val cost = cost(exposureNs, iso, boostPercent)
        val dark = if (throttled) cost > EXIT_COST else cost >= ENTER_COST
        if (dark == throttled) {
            pending = 0
            return false
        }
        if (++pending < if (dark) ENTER_RUNS else EXIT_RUNS) return false
        pending = 0
        throttled = dark
        return true
    }

    companion object {
        /** ISO 1600 at 1/60 s: AE at 60 fps has run out of exposure time and gain is high. */
        const val ENTER_COST = 1600.0 / 60
        /** ISO 600 at 1/60 s: comfortably bright again for 60 fps. */
        const val EXIT_COST = 600.0 / 60
        /** Agreeing evaluations before dropping to 30 (about 0.75 s at one per 15 frames at 60 fps). */
        const val ENTER_RUNS = 3
        /** Agreeing evaluations before going back to 60 (about 4 s at one per 15 frames at 30 fps). */
        const val EXIT_RUNS = 8

        /** No evaluations until the zoom has rested this long (lens switches change the exposure). */
        const val ZOOM_REST_MS = 500L

        fun zoomSettled(nowMs: Long, lastZoomChangeMs: Long): Boolean = nowMs - lastZoomChangeMs >= ZOOM_REST_MS

        fun cost(exposureNs: Long, iso: Int, boostPercent: Int = 100): Double =
            exposureNs / 1e9 * iso * boostPercent.coerceAtLeast(100) / 100.0

        /**
         * The frame rate Video asks for: [requestedFps] (null = Auto), except 60 becomes 30 while
         * [optimize] is on and the scene is dark ([throttled]). Only a 60 fps setting is touched.
         */
        fun effectiveFps(requestedFps: Int?, optimize: Boolean, throttled: Boolean): Int? =
            if (optimize && throttled && requestedFps != null && requestedFps > VideoStreamPolicy.AUTO_FPS) {
                VideoStreamPolicy.AUTO_FPS
            } else requestedFps

        /** Whether the scene needs watching at all (the setting is on and Video asks for 60). */
        fun applies(requestedFps: Int?, optimize: Boolean): Boolean =
            optimize && requestedFps != null && requestedFps > VideoStreamPolicy.AUTO_FPS
    }
}
