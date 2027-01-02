package com.fearmikey.camera.domain.model

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Video format (Settings > Video > Video format). Persisted by name in video_codec.
 * H.265 is the default; phones without encoder hardware for it record H.264 ([VideoEncodingPolicy.codecFor]).
 */
enum class VideoCodec {
    H264,
    HEVC,

    /** Shown only on phones with encoder hardware for it (VideoEncoders.offered). */
    AV1,
}

/** Audio format (Settings > Video > Audio format). Persisted by name in audio_codec. Files are MP4 either way. */
enum class AudioCodec { AAC, OPUS }

/**
 * Encoder decisions for the recording paths, free of Android types (VideoEncodingTest):
 * - which codec a recording uses ([codecFor]) and its bit rate ([bitRate]; CameraX picks its own
 *   for H.264 and H.265, see [setsCameraXBitRate]);
 * - whether CameraX Video records 10-bit HLG ([hdrFor]);
 * - the microphone field dimension Audio zoom asks for at a zoom ratio ([microphoneFieldDimension]).
 */
object VideoEncodingPolicy {

    /**
     * HEVC's bit rate relative to H.264 for the same picture: HEVC needs roughly 40% less
     * (Pixel's own camera records 1080p30 at ~10 Mbps HEVC vs ~17 Mbps H.264).
     */
    const val HEVC_BIT_RATE_FACTOR = 0.6

    /** AV1 needs a little less than HEVC. Phone encoders don't reach what slow software ones save. */
    const val AV1_BIT_RATE_FACTOR = 0.5

    /** The first Android version CameraX and MediaRecorder record AV1 on. */
    const val AV1_MIN_SDK = 34

    /** Never encode below this (very small or slow streams). */
    private const val MIN_BIT_RATE = 1_000_000

    /** What a recording is encoded with and the reason it is logged with. */
    data class CodecChoice(val codec: VideoCodec, val reason: String)

    /**
     * The codec for a recording: the [requested] one if the phone has encoder hardware that claims
     * the stream's size and rate ([available]), else H.265 under the same condition, else H.264.
     */
    fun codecFor(requested: VideoCodec, available: (VideoCodec) -> Boolean): CodecChoice {
        if (requested == VideoCodec.H264) return CodecChoice(VideoCodec.H264, "H.264 (as set)")
        if (available(requested)) return CodecChoice(requested, "${requested.name} (as set)")
        val codec = if (requested != VideoCodec.HEVC && available(VideoCodec.HEVC)) VideoCodec.HEVC else VideoCodec.H264
        return CodecChoice(codec, "${requested.name} set, but no ${requested.name} encoder for this recording: ${codec.name}")
    }

    /** The bit rate for [codec], given the H.264 bit rate a path would use. */
    fun bitRate(h264BitRate: Int, codec: VideoCodec): Int {
        val factor = when (codec) {
            VideoCodec.H264 -> return h264BitRate
            VideoCodec.HEVC -> HEVC_BIT_RATE_FACTOR
            VideoCodec.AV1 -> AV1_BIT_RATE_FACTOR
        }
        return (h264BitRate * factor).roundToInt().coerceAtLeast(minOf(MIN_BIT_RATE, h264BitRate))
    }

    /**
     * CameraX has to be told the bit rate: without a recorder profile for AV1 its own default
     * (18 Mbps at 1080p30) makes files bigger than H.264's.
     */
    fun setsCameraXBitRate(codec: VideoCodec): Boolean = codec == VideoCodec.AV1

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
