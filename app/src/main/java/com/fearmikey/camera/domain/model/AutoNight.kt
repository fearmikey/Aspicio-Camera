package com.fearmikey.camera.domain.model

/**
 * Whether the scene is so dark that Photo suggests Night, or with "Auto Night" takes the shot as one.
 * Free of Android types (AutoNightTest); CameraXProvider feeds it the viewfinder's capture results.
 *
 * Darkness is the exposure the viewfinder needs, in ISO-seconds (exposure time x ISO x post-RAW
 * boost). That is also what an ordinary photo would have to be taken with, so it says how noisy or
 * shaken one gets, on any lens: a telephoto with its smaller aperture asks for Night in brighter
 * light than the main camera.
 *
 * Night holds the user up for seconds, so in doubt it stays an ordinary photo. What Pixel Camera did
 * on the owner's phone (ISO-seconds from the photos): an ordinary photo at 16 (1x, a daylight room),
 * Night at 61 (1x, a lamp-lit room), at 91 (5x telephoto) and at 1650 (5x, a dark room). Somewhere
 * between 16 and 61 it switches; there are no pictures from in between.
 */
class AutoNight {

    /** The scene counts as dark (read from any thread). */
    @Volatile
    var dark: Boolean = false
        private set

    private var pending = 0
    private var judgedZoomMs = 0L
    /** Another picture than the one [dark] was decided for: judge it as if the camera had just started. */
    private var newPicture = false

    /** Forget the state (left Photo, another camera). Returns true when [dark] changed. */
    @Synchronized
    fun reset(): Boolean {
        val changed = dark
        dark = false
        pending = 0
        newPicture = false
        return changed
    }

    /**
     * Feeds one evaluation (exposure in ns, ISO, post-RAW boost in percent, 100 = none), with the time
     * and when the zoom last moved (same clock). Returns true when [dark] changed.
     */
    @Synchronized
    fun update(exposureNs: Long, iso: Int, boostPercent: Int, nowMs: Long, lastZoomChangeMs: Long): Boolean {
        if (lastZoomChangeMs != judgedZoomMs) {
            judgedZoomMs = lastZoomChangeMs
            newPicture = true
            pending = 0
        }
        // Mid-zoom the camera changes lenses, and exposure with them.
        if (!LowLightFps.zoomSettled(nowMs, lastZoomChangeMs)) return false
        val cost = LowLightFps.cost(exposureNs, iso, boostPercent)
        val now = if (dark && !newPicture) cost > EXIT_COST else cost > ENTER_COST
        if (now == dark && !newPicture) {
            pending = 0
            return false
        }
        if (now == dark) {
            // The new picture is as dark (or as light) as the old one: confirmed like a change.
            pending = minOf(pending, 0) - 1
            if (pending <= -RUNS) {
                pending = 0
                newPicture = false
            }
            return false
        }
        pending = maxOf(pending, 0) + 1
        if (pending < RUNS) return false
        pending = 0
        newPicture = false
        dark = now
        return true
    }

    companion object {
        /** ISO 1200 at 1/30 s. */
        const val ENTER_COST = 40.0
        /**
         * Dark until it is this much lighter (0.4 stops), so that the moon on the shutter doesn't
         * flicker. It was 20: a room at 20 to 40 then stayed dark after a look at something darker.
         */
        const val EXIT_COST = 30.0
        /** Agreeing evaluations for a change (auto-exposure settles after a restart). */
        const val RUNS = 2
    }
}
