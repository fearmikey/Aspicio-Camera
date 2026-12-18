package com.fearmikey.camera.domain.model

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Video format (Settings > Video > Video format). Persisted by name in video_codec.
 * H.264 is the default: every player and editor opens it.
 */
enum class VideoCodec(val label: String, val description: String) {
    H264("H.264", "Plays everywhere"),
    HEVC(
        "H.265 (HEVC)",
        "About 40% smaller files at the same quality; some older players and editors can't open them. " +
            "Video mode uses it with HDR video on (CameraX can't pick the codec otherwise yet); " +
            "slow motion, time lapse and lenses recorded through Camera2 always use it",
    ),
}

/**
 * Encoder decisions for the recording paths, free of Android types (VideoEncodingTest):
 * - which codec a MediaRecorder recording uses ([codecFor]) and its bit rate ([bitRate]);
 * - whether CameraX Video records 10-bit HLG ([hdrFor]);
 * - the microphone field dimension Audio zoom asks for at a zoom ratio ([microphoneFieldDimension]).
 */
object VideoEncodingPolicy {

    /**
     * HEVC's bit rate relative to H.264 for the same picture: HEVC needs roughly 40% less
     * (Pixel's own camera records 1080p30 at ~10 Mbps HEVC vs ~17 Mbps H.264).
     */
    const val HEVC_BIT_RATE_FACTOR = 0.6

    /** Never encode below this (very small or slow streams). */
    private const val MIN_BIT_RATE = 1_000_000

    /** What a recording is encoded with and the reason it is logged with. */
    data class CodecChoice(val codec: VideoCodec, val reason: String)

    /**
     * The codec for a MediaRecorder recording: the [requested] one, except HEVC falls back to
     * H.264 when no encoder on the phone claims the stream's size and rate.
     */
    fun codecFor(requested: VideoCodec, hevcEncoderAvailable: Boolean): CodecChoice = when {
        requested == VideoCodec.H264 -> CodecChoice(VideoCodec.H264, "H.264 (as set)")
        hevcEncoderAvailable -> CodecChoice(VideoCodec.HEVC, "HEVC (as set)")
        else -> CodecChoice(VideoCodec.H264, "HEVC set, but no HEVC encoder for this size and rate: H.264")
    }

    /** The bit rate for [codec], given the H.264 bit rate a path would use. */
    fun bitRate(h264BitRate: Int, codec: VideoCodec): Int = when (codec) {
        VideoCodec.H264 -> h264BitRate
        VideoCodec.HEVC -> (h264BitRate * HEVC_BIT_RATE_FACTOR).roundToInt().coerceAtLeast(minOf(MIN_BIT_RATE, h264BitRate))
    }

    /** Whether Video records HDR, and why (logged once per bind). */
    data class HdrChoice(val hlg: Boolean, val reason: String)

    /**
     * CameraX Video in 10-bit HLG when [requested] and the camera's recorder lists HLG among its
     * dynamic ranges ([hlgSupported]); CameraX then encodes it as HEVC Main10 on its own.
     */
    fun hdrFor(requested: Boolean, hlgSupported: Boolean, supportedRanges: String = ""): HdrChoice = when {
        !requested -> HdrChoice(false, "HDR video off: SDR")
        hlgSupported -> HdrChoice(true, "HDR video on: HLG 10-bit (camera lists $supportedRanges)")
        else -> HdrChoice(false, "HDR video on, but the camera has no HLG 10-bit recording (lists $supportedRanges): SDR")
    }

    /** Zoom at which Audio zoom narrows the microphones all the way (field dimension 1). */
    const val AUDIO_ZOOM_FULL_RATIO = 8f

    /**
     * MediaRecorder.setPreferredMicrophoneFieldDimension for a recording at [zoomRatio]: 0 at
     * 1x (normal), rising with log2 of the zoom to 1 at [AUDIO_ZOOM_FULL_RATIO] (2x = 1/3,
     * 4x = 2/3), and negative below 1x down to -1 at 0.5x (wider pickup for the ultrawide).
     * The front camera keeps 0: the person talking is next to the phone, not far away.
     */
    fun microphoneFieldDimension(zoomRatio: Float, frontCamera: Boolean = false): Float {
        if (frontCamera || zoomRatio <= 0f || zoomRatio.isNaN()) return 0f
        val stops = ln(zoomRatio.toDouble()) / ln(2.0)
        val value = if (stops >= 0) stops / (ln(AUDIO_ZOOM_FULL_RATIO.toDouble()) / ln(2.0)) else stops
        return value.toFloat().coerceIn(-1f, 1f)
    }
}
