package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** "Mic level" (Settings > Video): how much louder or quieter than the microphone a video's sound is saved. */
object MicLevel {
    const val MIN_DB = -15
    const val MAX_DB = 20
    /** The sound is left exactly as recorded. */
    const val DEFAULT_DB = 0

    fun clamp(db: Int): Int = db.coerceIn(MIN_DB, MAX_DB)
}

/** Shown next to the recording time while the sound is too loud. */
enum class SoundWarning {
    NONE,
    /** The boost makes the limiter work hard all the time: a lower Mic level helps. */
    LEVEL_TOO_HIGH,
    /** The microphone's signal is cut off before the app gets it: no setting repairs that. */
    INPUT_CLIPPED,
}

/**
 * Applies [gainDb] to one recording's 16-bit sound and watches for clipping. One instance per
 * recording, used from one thread; the state carries over from buffer to buffer.
 *
 * - 0 dB copies the samples unchanged.
 * - A boost runs through a peak limiter, the same gain for all channels, whose output never passes
 *   [CEILING]. It looks ahead only within the buffer it was given and turns down in time for a peak;
 *   for a peak at the very start of a buffer it turns down at once. So the sound is never delayed
 *   against the picture.
 */
class MicGain(private val sampleRate: Int, private val channels: Int, gainDb: Int) {
    private val gain = 10f.pow(MicLevel.clamp(gainDb) / 20f)
    private val unchanged = MicLevel.clamp(gainDb) == 0

    /** The limiter's factor (1 = not limiting) for the last frame. */
    private var limit = 1f
    private var limitHold = 0
    /** The limiter's factor per frame of the current buffer. */
    private var limits = FloatArray(0)
    private val attackStep = 1f / (sampleRate * ATTACK_S)
    private val release = 1 - exp(-1f / (sampleRate * RELEASE_S))
    private val limitHoldFrames = (sampleRate * LIMIT_HOLD_S).roundToInt()

    /** How much the limiter has turned down lately, in dB (smoothed over [REDUCTION_S]). */
    private var reductionDb = 0f
    /** Full-scale samples in a row, per channel. */
    private val fullScaleRun = IntArray(channels)
    private val warningHoldFrames = (sampleRate * WARNING_HOLD_S).roundToInt()
    private var levelHold = 0
    private var inputHold = 0

    /** What to show now; each cause stays for [WARNING_HOLD_S] of sound after it was last heard. */
    val warning: SoundWarning
        get() = when {
            // First, because lowering the level doesn't repair it.
            inputHold > 0 -> SoundWarning.INPUT_CLIPPED
            levelHold > 0 -> SoundWarning.LEVEL_TOO_HIGH
            else -> SoundWarning.NONE
        }

    /** Processes [count] interleaved samples of [input] into [output]. */
    fun process(input: ShortArray, output: ShortArray, count: Int) {
        val frames = count / channels
        val clipped = watchInput(input, frames)
        if (unchanged) {
            input.copyInto(output, 0, 0, count)
        } else {
            val limiting = gain > 1f
            // Only rounding could get there: the limiter keeps a boost below it.
            val top = if (limiting) CEILING else Short.MAX_VALUE.toInt()
            if (limiting) planLimits(input, frames)
            for (frame in 0 until frames) {
                val factor = if (limiting) gain * limits[frame] else gain
                for (i in frame * channels until (frame + 1) * channels) {
                    output[i] = (input[i] * factor).roundToInt().coerceIn(-top, top).toShort()
                }
            }
            // Not a whole frame (never seen): leave it alone.
            for (i in frames * channels until count) output[i] = input[i]
        }
        inputHold = if (clipped) warningHoldFrames else max(0, inputHold - frames)
        levelHold = if (reductionDb >= WARN_REDUCTION_DB) warningHoldFrames else max(0, levelHold - frames)
    }

    /** Whether the microphone's own signal reached full scale for [FULL_SCALE_RUN] samples in a row. */
    private fun watchInput(input: ShortArray, frames: Int): Boolean {
        var clipped = false
        for (channel in 0 until channels) {
            var run = fullScaleRun[channel]
            for (frame in 0 until frames) {
                if (abs(input[frame * channels + channel].toInt()) >= FULL_SCALE) {
                    if (++run >= FULL_SCALE_RUN) clipped = true
                } else {
                    run = 0
                }
            }
            fullScaleRun[channel] = run
        }
        return clipped
    }

    private fun planLimits(input: ShortArray, frames: Int) {
        if (frames == 0) return
        if (limits.size < frames) limits = FloatArray(frames)
        // What each frame needs, and a ramp down to it before it comes.
        var next = 1f
        for (frame in frames - 1 downTo 0) {
            var peak = 0
            for (i in frame * channels until (frame + 1) * channels) peak = max(peak, abs(input[i].toInt()))
            val boosted = peak * gain
            val needed = if (boosted > CEILING) CEILING / boosted else 1f
            next = min(needed, next + attackStep)
            limits[frame] = next
        }
        // Then held for a moment and let go slowly, so it doesn't follow the waveform.
        var sum = 0f
        for (frame in 0 until frames) {
            when {
                limits[frame] <= limit -> {
                    limit = limits[frame]
                    limitHold = limitHoldFrames
                }
                limitHold > 0 -> limitHold--
                else -> limit = min(limits[frame], limit + (1 - limit) * release)
            }
            limits[frame] = limit
            sum += limit
        }
        val now = -20 * log10(sum / frames)
        reductionDb += (now - reductionDb) * (1 - exp(-frames / (sampleRate * REDUCTION_S)))
    }

    companion object {
        /** About -1 dBFS: the loudest sample a boost produces. */
        const val CEILING = 29204
        const val WARNING_HOLD_S = 2f
        private const val FULL_SCALE = 32760
        private const val FULL_SCALE_RUN = 3
        private const val ATTACK_S = 0.002f
        private const val LIMIT_HOLD_S = 0.02f
        private const val RELEASE_S = 0.15f
        private const val REDUCTION_S = 1f
        private const val WARN_REDUCTION_DB = 4f
    }
}
