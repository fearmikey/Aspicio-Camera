package com.fearmikey.camera.domain.model

import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Exposure planning for the Night stack: how long each frame exposes, with how much gain, and
 * how many frames there are. Pure (unit-tested in NightExposureTest); Camera2Provider.captureStack
 * applies the result.
 *
 * Two things decide a night photo: how much light the frames collect, and that the scene sits
 * well above the bottom of the 8-bit frames (a room that comes out at 0-2 code values cannot be
 * brightened afterwards, however many frames are averaged).
 *  - Auto-exposure is only trusted while it converges. In a dark room it is pinned at its limit
 *    and the viewfinder stays black, so a test frame is measured ([brightenFor]) and the plan
 *    is raised by what is missing ([plan]'s `brighten`).
 *  - Brightness goes into exposure time first: up to the hand-holdable time, and in the dark
 *    (where the gain would pass [LONG_FRAME_ISO]) up to [longestFrameNs]. The rest is ISO, then
 *    the ISP's post-RAW boost, then a gain applied when the stack is merged.
 *  - The burst has to fit into what the lead-in leaves of the time the phone may be held still
 *    ([NightHoldLimit]). Where that is less than the scene needs, the frames fill it exactly: as
 *    long as they may be, as many as fit.
 */
object NightExposure {
    const val FRAMES_MIN = 6
    const val FRAMES_MAX = 12 // very dark scenes
    /** Where even the longest frames need more gain than [SHORT_OF_LIGHT_ISO]: as many as the merge holds (night::kMaxFrames). */
    const val FRAMES_MAX_DARK = 16
    const val VERY_DARK_ISO_SECONDS = 400.0
    const val SHORT_OF_LIGHT_ISO = 6_400.0
    /** At most this many times the metered exposure time (bright scenes keep short frames). */
    const val EXPOSURE_STRETCH = 4L
    /**
     * Frames aren't stretched for less gain than this: several of them are clean enough, and shorter ones
     * are sharper. (A lit room had 1/8 s at ISO 155 where Pixel Camera took 1/24 s at ISO 376.)
     */
    const val CLEAN_ISO = 400.0
    /** Dim scenes: frames slightly brighter than auto-exposure wanted; the merge brightens further. */
    const val CAPTURE_GAIN = 1.25
    /** ISO-seconds from which [CAPTURE_GAIN] applies. A lit room only got washed-out walls from it. */
    const val DIM_ISO_SECONDS = 150.0
    /** Past this ISO-equivalent gain a frame gets a longer exposure than the usual handheld limit. */
    const val LONG_FRAME_ISO = 3200.0
    /** Brightness the sensor settings could not reach, applied in the merge. */
    const val MAX_MERGE_GAIN = 4.0
    /**
     * Ceiling for the total amplification (ISO x post-RAW boost x merge gain) once a test frame
     * asks for more than auto-exposure metered. A few seconds of light are all there is: past
     * this the picture gets no more detail, only brighter noise, so a scene that dark stays
     * dim. (Pixel's Night Sight shot the owner's dark-hallway comparison at ISO 16500, 0.38 s.)
     */
    const val MAX_SENSITIVITY = 25_600.0

    /**
     * Ceiling with the merge's gain included: averaging the frames and noise reduction carry two
     * stops more than a single frame. Without them a dark room at 5x came out nearly black.
     */
    const val MAX_MERGED_SENSITIVITY = 4 * MAX_SENSITIVITY

    /** A test frame is fine as it is when it asks for less than this. */
    const val PROBE_TOLERANCE = 1.3
    /** See [meterAgrees]. */
    const val METER_TOLERANCE = 1.12
    /** Largest correction from one test frame (4 EV): a black frame says "more", not how much. */
    const val MAX_BRIGHTEN = 16.0
    /** Test frame targets in linear light: the mean, and the 99th percentile (lamps aside). */
    const val FRAME_MEAN = 0.06
    const val FRAME_HIGH = 0.18

    /** What the camera can do. [boostRange]: post-RAW boost (100 = none), null without that control. */
    data class Limits(
        val exposureRangeNs: LongRange,
        val isoRange: IntRange,
        val boostRange: IntRange?,
        /** Longest hand-holdable exposure for an ordinary frame (already divided by the zoom). */
        val handheldMaxNs: Long,
        /** Zoom ratio, 1 or more. */
        val zoom: Float = 1f,
        /** [handheldMaxNs] at 1x. */
        val handheldMax1xNs: Long = handheldMaxNs,
        val hasOis: Boolean,
        /** Shortest frame duration of the capture stream at the stack's size. */
        val minFrameNs: Long,
        /**
         * Magnification of the lens that is really in use (1 = the main camera), null if unknown. In
         * the dark a phone shoots 5x as a crop of its main camera.
         */
        val lensZoom: Float? = null,
    )

    /** Converged (or pinned) auto-exposure. [boost] 100 = none. */
    data class Metered(val exposureNs: Long, val iso: Int, val boost: Int?)

    data class Plan(
        val exposureNs: Long,
        val iso: Int,
        val boost: Int?,
        /** Minimum gain for the merge: brightness the sensor settings could not reach. */
        val digitalGain: Float,
        /** Most the merge may brighten: up to [MAX_MERGED_SENSITIVITY] in total, never less than [digitalGain]. */
        val maxMergeGain: Float,
        val frames: Int,
        /** Planned length of the burst: the frames follow each other without a gap. */
        val burstNs: Long,
    )

    /** Metered exposure "amount" in ns x ISO, with the ISP's post-RAW gain folded in. */
    fun meteredAmount(metered: Metered): Double =
        metered.exposureNs.toDouble() * metered.iso * (metered.boost ?: 100).coerceAtLeast(100) / 100.0

    /**
     * Longest frame in the dark. With optical stabilization 8/3 of the handheld limit (1/3 s at
     * 1x): OIS holds the image still within the frame and alignment takes care of the drift
     * between frames. Zoomed in it falls with the square root of the zoom: strictly by the zoom a
     * dark 5x photo had 1/11 s frames, a fifth of what Pixel Camera used for the same scene.
     * What counts is the lens: a crop of the main camera has pixels as coarse as at 1x, so shake
     * costs it no more detail than there, and it gets the 1x time.
     * Without it every frame is smeared by hand shake, so only twice the limit.
     */
    fun longestFrameNs(limits: Limits): Long {
        val zoom = limits.zoom.coerceAtLeast(1f)
        val lens = (limits.lensZoom ?: zoom).coerceIn(1f, zoom)
        return if (limits.hasOis) {
            maxOf(limits.handheldMaxNs, (limits.handheldMax1xNs / sqrt(lens)).toLong()) * 8 / 3
        } else {
            (if (limits.lensZoom == null) limits.handheldMaxNs else maxOf(limits.handheldMaxNs, (limits.handheldMax1xNs / lens).toLong())) * 2
        }
    }

    /**
     * [brighten]: how much brighter than the metered exposure the frames have to be (1 while
     * auto-exposure is trusted, more after a dark test frame). [availableNs]: time the burst may
     * take (NightHoldLimit.burstLeftNs).
     */
    fun plan(metered: Metered, limits: Limits, brighten: Double = 1.0, availableNs: Long): Plan {
        val amount = meteredAmount(metered) * brighten.coerceAtLeast(1.0)
        val captureGain = if (amount / 1e9 >= DIM_ISO_SECONDS) CAPTURE_GAIN else 1.0
        val target = amount * captureGain

        // Longer than the viewfinder's frames only as far as that saves gain worth saving.
        var exposure = minOf(metered.exposureNs * EXPOSURE_STRETCH, limits.handheldMaxNs, maxOf(metered.exposureNs, (target / CLEAN_ISO).toLong()))
        // Dark: rather a longer frame than more gain.
        if (target / exposure > LONG_FRAME_ISO) {
            exposure = (target / LONG_FRAME_ISO).toLong().coerceIn(exposure, maxOf(exposure, longestFrameNs(limits)))
        }
        // So dark that the gain is at its ceiling: only a longer frame gets brighter then (Pixel Camera
        // takes 0.49 s in the dark, handheld).
        if (limits.hasOis && target / exposure > MAX_SENSITIVITY) {
            exposure = (target / MAX_SENSITIVITY).toLong().coerceIn(exposure, maxOf(exposure, longestFrameNs(limits) * 3 / 2))
        }
        // Bright: don't go below the base ISO, shorten the exposure instead.
        if (target / exposure < limits.isoRange.first) exposure = (target / limits.isoRange.first).toLong()
        exposure = exposure.coerceIn(limits.exposureRangeNs.first, limits.exposureRangeNs.last)

        // Darker scenes get more frames (averaging N cuts the noise by sqrt(N)), as far as there is time.
        val isoSeconds = amount / 1e9
        val wanted = when {
            target / exposure > SHORT_OF_LIGHT_ISO && exposure >= longestFrameNs(limits) -> FRAMES_MAX_DARK
            isoSeconds >= VERY_DARK_ISO_SECONDS -> FRAMES_MAX
            isoSeconds >= 150 -> 10
            isoSeconds >= 50 -> 8
            else -> FRAMES_MIN
        }
        val pace = maxOf(exposure, limits.minFrameNs)
        var frames = wanted
        if (wanted * pace > availableNs) {
            // Slightly shorter frames use the time up: 2.6 s are 8 x 0.325 s rather than 7 x 0.333 s.
            frames = ceil(availableNs.toDouble() / pace - FRAME_SLACK).toInt().coerceIn(NightHoldLimit.MIN_FRAMES, wanted)
            exposure = (availableNs / frames).coerceIn(minOf(exposure, limits.handheldMaxNs), exposure)
        }

        // A test frame can ask for more than the light supports; what AE itself metered stands.
        val metered1x = meteredAmount(metered) * captureGain / exposure
        val sensitivity = (target / exposure).coerceAtMost(maxOf(MAX_SENSITIVITY, metered1x))
        val iso = sensitivity.toInt().coerceIn(limits.isoRange.first, limits.isoRange.last)
        var remaining = sensitivity / iso
        val boost = limits.boostRange?.let { (remaining * 100).roundToInt().coerceIn(it.first, it.last) }
        if (boost != null) remaining /= boost / 100.0
        val digitalGain = remaining.coerceIn(1.0, MAX_MERGE_GAIN)
        val delivered = iso * (boost ?: 100) / 100.0
        val maxMergeGain = (MAX_MERGED_SENSITIVITY / delivered).coerceAtLeast(digitalGain)

        return Plan(exposure, iso, boost, digitalGain.toFloat(), maxMergeGain.toFloat(), frames, frames * maxOf(exposure, limits.minFrameNs))
    }

    /** A frame may get this share shorter so that one more fits. */
    private const val FRAME_SLACK = 0.25

    /** Longest exposure of the frame that measures the light ([checkFrame]). */
    const val CHECK_FRAME_NS = 66_000_000L

    /**
     * The frame that is measured before the burst: as bright as the frames of [plan], but short, with
     * the gain that takes. It isn't merged. A camera that can't reach the gain exposes it longer.
     */
    fun checkFrame(plan: Plan, limits: Limits): CheckFrame {
        val amount = plan.exposureNs.toDouble() * plan.iso * (plan.boost ?: 100) / 100.0
        val most = limits.isoRange.last * (limits.boostRange?.last ?: 100) / 100.0
        val exposure = maxOf(CHECK_FRAME_NS, (amount / most).toLong()).coerceAtMost(plan.exposureNs)
        val sensitivity = amount / exposure
        val iso = sensitivity.toInt().coerceIn(limits.isoRange.first, limits.isoRange.last)
        val boost = limits.boostRange?.let { (sensitivity / iso * 100).roundToInt().coerceIn(it.first, it.last) }
        return CheckFrame(exposure, iso, boost)
    }

    data class CheckFrame(val exposureNs: Long, val iso: Int, val boost: Int?)

    /**
     * How much of [planned] (ns x ISO, boost included) the camera [delivered], when it falls short
     * of it (a lens may not reach the gain the camera lists); 1 when it did as asked. The merge may
     * make up for the rest.
     */
    fun shortfall(planned: Double, delivered: Double?): Double {
        if (delivered == null || delivered <= 0.0 || planned <= 0.0) return 1.0
        val share = delivered / planned
        return if (share < DELIVERED_AS_ASKED) share.coerceAtLeast(1.0 / MAX_MERGE_GAIN) else 1.0
    }

    /** Whether [frames] at this [sensitivity] (ISO x boost) are clean once averaged, without the camera's noise reduction. */
    fun averagesClean(sensitivity: Double, frames: Int): Boolean = frames >= 8 && sensitivity <= LONG_FRAME_ISO * 1.1

    /** Rounding and quantized gains stay well above this. */
    private const val DELIVERED_AS_ASKED = 0.85

    /**
     * Whether auto-exposure is stuck at its limit: [unchanged] results in a row were the same, and
     * it isn't simply that it has not started ([moved]: the values have changed at all, out of
     * [results] so far).
     */
    fun isPinned(unchanged: Int, moved: Boolean, results: Int): Boolean =
        unchanged >= PINNED_RESULTS && (moved || results >= PINNED_FROM_START)

    private const val PINNED_RESULTS = 6
    private const val PINNED_FROM_START = 12

    /**
     * How much brighter the frames should be, from a test frame's 8-bit luma [histogram] (256
     * bins): enough for the mean to reach [FRAME_MEAN], but not so much that the 99th percentile
     * passes [FRAME_HIGH] (a lit doorway in a black hallway sets the exposure, not the hallway;
     * lamps are the top percent and may clip). 1 = fine as it is; never less, since a frame
     * auto-exposure was happy with is left alone. [evBias]: the user's exposure compensation,
     * which moves both targets (a deliberately dark shot stays dark).
     */
    fun brightenFor(histogram: IntArray, evBias: Double = 0.0): Double {
        val total = histogram.sumOf { it.toLong() }
        if (histogram.size != 256 || total == 0L) return 1.0
        var sum = 0.0
        var seen = 0L
        var high = -1
        for (code in 0..255) {
            sum += histogram[code] * srgbToLinear(code / 255.0)
            seen += histogram[code]
            if (high < 0 && seen >= total * 0.99) high = code
        }
        // Half a code value: below that the frame holds no measurement, only "too dark".
        val floor = srgbToLinear(0.5 / 255.0)
        val mean = (sum / total).coerceAtLeast(floor)
        val top = srgbToLinear(high / 255.0).coerceAtLeast(floor)
        val bias = 2.0.pow(evBias)
        return minOf(FRAME_MEAN * bias / mean, FRAME_HIGH * bias / top).coerceIn(1.0, MAX_BRIGHTEN)
    }

    /** Frames held back until the merge picks its reference (night::kReferenceCandidates): not aligned yet. */
    const val UNALIGNED_FRAMES = 3

    /**
     * The new session's auto-exposure meters what the viewfinder's had settled on ([viewfinder]; null:
     * unknown), within a sixth of a stop.
     */
    fun meterAgrees(now: Metered?, viewfinder: Metered?): Boolean {
        if (now == null || viewfinder == null) return false
        return meteredAmount(now) / meteredAmount(viewfinder) in 1 / METER_TOLERANCE..METER_TOLERANCE
    }

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
}
