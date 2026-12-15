package com.fearmikey.camera.domain.model

/** A MediaRecorder output size a lens offers, with its minimum frame duration (ns, 0 = not reported). */
data class LensVideoStream(val width: Int, val height: Int, val minFrameDurationNs: Long)

/** What the Camera2 lens-video path records: stream size, AE target fps range, encoder rate and bit rate. */
data class LensVideoConfig(
    val width: Int,
    val height: Int,
    val fpsRange: IntRange,
    val encoderFps: Int,
    val bitRate: Int,
    /** Why the result differs from the request (e.g. 60 fps not offered at 4K), else null. */
    val note: String? = null,
)

/**
 * Settings for ordinary video from a lens CameraX has no recorder profiles for (pure Kotlin,
 * unit-tested in LensVideoTest). The resolution preference wins over the frame rate: when the
 * lens can't run 60 fps at the chosen size, the clip stays at that size and drops to 30 fps.
 */
object LensVideo {
    const val UHD_WIDTH = 3840
    const val FHD_WIDTH = 1920
    private const val BIT_RATE_4K = 40_000_000
    private const val BIT_RATE_1080P = 16_000_000

    /** 60 fps needs more bits per second for the same quality; 1.5x keeps the per-frame budget sensible. */
    private const val BIT_RATE_60_FACTOR = 1.5

    /** Longest frame duration (ns) a stream may report and still keep up with [fps] (1 µs rounding slack). */
    fun maxFrameDurationNs(fps: Int): Long = 1_000_000_000L / fps + 1_000

    /**
     * @param frameRate the Frame rate preference
     * @param maxWidth widest stream allowed by the resolution preference ([UHD_WIDTH] or [FHD_WIDTH])
     * @param streams the lens's MediaRecorder output sizes
     * @param aeRanges CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES as closed ranges
     */
    fun choose(
        frameRate: VideoFrameRate,
        maxWidth: Int,
        streams: List<LensVideoStream>,
        aeRanges: List<IntRange>,
    ): LensVideoConfig {
        val stream = streams
            .filter { it.width <= maxWidth && it.width * 9 == it.height * 16 }
            .maxByOrNull { it.width * it.height }
            ?: LensVideoStream(FHD_WIDTH, 1080, 0)
        val baseBitRate = if (stream.width >= UHD_WIDTH) BIT_RATE_4K else BIT_RATE_1080P

        var note: String? = null
        if (frameRate == VideoFrameRate.FPS_60) {
            val has60Range = aeRanges.any { it.first == 60 && it.last == 60 }
            val fast = stream.minFrameDurationNs in 1..maxFrameDurationNs(60)
            if (has60Range && fast) {
                return LensVideoConfig(
                    stream.width, stream.height, 60..60, 60, (baseBitRate * BIT_RATE_60_FACTOR).toInt(),
                )
            }
            note = when {
                !has60Range -> "60 fps not offered by this lens (no 60-60 AE range); recording 30 fps"
                else -> "60 fps not offered at ${stream.width}x${stream.height} " +
                    "(min frame ${stream.minFrameDurationNs} ns); keeping the resolution, recording 30 fps"
            }
        }

        // A fixed 30-30 range gives a steady rate; otherwise the 30 fps range with the highest floor.
        val range = aeRanges.filter { it.last == 30 }.maxByOrNull { it.first } ?: 30..30
        if (range.first != 30) {
            note = listOfNotNull(note, "no fixed 30 fps AE range; using ${range.first}-${range.last}").joinToString("; ")
        }
        return LensVideoConfig(stream.width, stream.height, range, 30, baseBitRate, note)
    }
}
