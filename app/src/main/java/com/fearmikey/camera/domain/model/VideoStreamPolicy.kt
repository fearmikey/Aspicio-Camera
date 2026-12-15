package com.fearmikey.camera.domain.model

/**
 * Video mode's stream choices in CameraXProvider, kept free of Android types so they can be
 * unit tested (VideoStreamPolicyTest):
 * - the AE target frame rate range ([aeRange]): Auto runs a steady 30 fps instead of leaving the
 *   range to the camera (which may drop to 15-24 fps indoors and makes the viewfinder lag);
 * - whether the bound streams can really run 60 fps ([streamsAllow]): the AE range list alone
 *   says nothing about the recorder's size (e.g. many phones list (60,60) but record 4K at 30);
 * - the recorder quality the QualitySelector settles on ([recorderQuality]) and the size the
 *   snapshot-while-recording ImageCapture asks for ([snapshotTarget]): the video's size, not the
 *   sensor's ~50 MP, which keeps the three-stream session light.
 */
object VideoStreamPolicy {

    /** A CONTROL_AE_TARGET_FPS_RANGE entry. */
    data class FpsRange(val lower: Int, val upper: Int) {
        override fun toString() = "[$lower, $upper]"
    }

    /** Auto's frame rate: what phone video apps record at by default. */
    const val AUTO_FPS = 30

    /**
     * Two percent slack on frame durations: HALs report 1/60 s as 16_666_666 ns, 16_666_667 ns
     * or a rounded 16_700_000 ns.
     */
    private const val FRAME_DURATION_SLACK = 1.02

    /** The decision applied in Video mode and the reason it is logged with. */
    data class Choice(val range: FpsRange?, val reason: String)

    /**
     * AE range for [requestedFps] (null = Auto) from the camera's [available] ranges:
     * - a fixed rate the camera lists as (fps, fps) is pinned as is;
     * - Auto (and a fixed rate the camera doesn't list) prefers a steady (30, 30); when the camera
     *   has none, the variable range ending at 30 with the highest lower bound (e.g. (24, 30) over
     *   (15, 30)), so dim scenes may stretch the exposure as little as possible;
     * - null when nothing ends at 30 either: the camera picks on its own, as before.
     */
    fun aeRange(available: List<FpsRange>, requestedFps: Int?): FpsRange? {
        if (requestedFps != null) {
            available.firstOrNull { it.lower == requestedFps && it.upper == requestedFps }?.let { return it }
        }
        return available.firstOrNull { it.lower == AUTO_FPS && it.upper == AUTO_FPS }
            ?: available.filter { it.upper == AUTO_FPS && it.lower in 1 until AUTO_FPS }.maxByOrNull { it.lower }
    }

    /**
     * Whether streams whose slowest minimum frame duration is [minFrameDurationNs] can run at
     * [fps]. Null or non-positive (unknown) counts as yes, like before this check existed.
     */
    fun streamsAllow(fps: Int, minFrameDurationNs: Long?): Boolean {
        if (minFrameDurationNs == null || minFrameDurationNs <= 0L || fps <= 0) return true
        return minFrameDurationNs <= 1_000_000_000.0 / fps * FRAME_DURATION_SLACK
    }

    /**
     * The full Video decision: [aeRange], except that a fixed rate above 30 (60 fps) is only
     * pinned when the bound streams can deliver it ([streamsAllow] with
     * [streamMinFrameDurationNs], the slowest of the preview's and recorder's sizes); otherwise
     * it falls back to Auto's steady 30 and says why.
     */
    fun choose(available: List<FpsRange>, requestedFps: Int?, streamMinFrameDurationNs: Long?): Choice {
        val wanted = aeRange(available, requestedFps)
        val label = requestedFps?.let { "$it fps" } ?: "Auto"
        if (wanted == null) return Choice(null, "$label: no AE range ending at $AUTO_FPS, camera default")
        if (requestedFps != null && wanted.lower != requestedFps) {
            return Choice(wanted, "$label: camera has no ($requestedFps, $requestedFps) range, using $wanted")
        }
        if (wanted.lower > AUTO_FPS && !streamsAllow(wanted.lower, streamMinFrameDurationNs)) {
            val fallback = aeRange(available, null)
            val maxFps = streamMinFrameDurationNs?.let { 1_000_000_000L / it }
            return Choice(
                fallback,
                "$label: bound streams need $streamMinFrameDurationNs ns per frame (max ~$maxFps fps), using ${fallback ?: "camera default"}"
            )
        }
        return Choice(wanted, "$label: $wanted")
    }

    /** CameraX recorder qualities, highest first (Quality.UHD/FHD/HD/SD). */
    enum class RecorderQuality { UHD, FHD, HD, SD }

    /**
     * The quality CameraXProvider's QualitySelector resolves to on a camera supporting
     * [supported]: 4K = UHD, else the next lower one; 1080p = FHD, else lower, else higher.
     */
    fun recorderQuality(resolution: VideoResolution, supported: Collection<RecorderQuality>): RecorderQuality? {
        val all = RecorderQuality.entries
        val target = when (resolution) {
            VideoResolution.RES_4K -> RecorderQuality.UHD
            VideoResolution.RES_1080P -> RecorderQuality.FHD
        }
        if (target in supported) return target
        val lower = all.drop(target.ordinal + 1).firstOrNull { it in supported }
        if (lower != null || resolution == VideoResolution.RES_4K) return lower
        return all.take(target.ordinal).lastOrNull { it in supported }
    }

    /**
     * Landscape size the video modes' ImageCapture (snapshot while recording) aims for: the
     * video's own 16:9 size, so a snapshot matches the clip and the session stays light.
     */
    fun snapshotTarget(resolution: VideoResolution): Pair<Int, Int> = when (resolution) {
        VideoResolution.RES_4K -> 3840 to 2160
        VideoResolution.RES_1080P -> 1920 to 1080
    }
}
