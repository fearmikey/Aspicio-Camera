package com.fearmikey.camera.domain.model

import androidx.compose.runtime.Immutable

@Immutable
data class UserPreferences(
    val aspectRatio: AspectRatio = AspectRatio.RATIO_4_3,
    val videoResolution: VideoResolution = VideoResolution.RES_1080P,
    /** "Framing hints": horizon and top-down levels. */
    val showLeveler: Boolean = true,
    val locationTagging: Boolean = false,
    /** Folders for new photos and videos, not Astro's (see [SaveFolders]); read by MediaSaver as each save starts. */
    val saveFolders: SaveFolders = SaveFolders(),
    val cameraSounds: Boolean = true,
    val gridMode: GridMode = GridMode.OFF,
    val mirrorSelfies: Boolean = false,
    val timerLight: Boolean = false,
    /** Underwater color restoration for viewfinder, photos and video (see [UnderwaterColor]); off by default. */
    val underwater: Boolean = false,
    val timer: TimerMode = TimerMode.OFF,
    /** Auto Night by default: no flash, dark Photo scenes use the Night pipeline. */
    val lightMode: LightMode = LightMode.AUTO_NIGHT_SIGHT,
    /** The rear light helps a tap to focus in the dark (see [FocusLight]); off by default. */
    val focusLight: FocusLightMode = FocusLightMode.OFF,
    val macroFocus: MacroMode = MacroMode.OFF,
    val resolution: ResolutionMode = ResolutionMode.MP_12,
    val saveMode: ImageSaveMode = ImageSaveMode.JPEG,
    val gestureTrigger: Boolean = false,
    /** The sheet that explains the palm timer was shown (CameraUiState.showsPalmTimerIntro); once per install. */
    val palmTimerIntroSeen: Boolean = false,
    /** Video stabilization strength (see [VideoStabilization], mapped by [VideoStabilizationPolicy]). */
    val videoStabilization: VideoStabilization = VideoStabilization.STANDARD,
    /** PHOTO mode captures an exposure bracket and fuses it (Camera2 HDR pipeline). */
    val hdrPhoto: Boolean = false,
    /** Photo mode saves Ultra HDR JPEGs (JPEG_R: SDR JPEG + gain map) where the camera offers them (see [PhotoColor]). */
    val ultraHdr: Boolean = true,
    /** Camera2 photos (HDR, Night, Long exposure, RAW + JPEG) use Display P3 where the camera offers it (see [PhotoColor]). */
    val richColor: Boolean = false,
    /** Photo mode photos also carry a short clip from around the shutter ([MotionPhoto]); off by default. */
    val motionPhoto: Boolean = false,
    /** Those clips have sound: the microphone then runs while Photo mode is open. Off by default. */
    val motionPhotoSound: Boolean = false,
    val videoFrameRate: VideoFrameRate = VideoFrameRate.AUTO,
    /** Video format for recordings (see [VideoCodec], applied per path by [VideoEncodingPolicy]). */
    val videoCodec: VideoCodec = VideoCodec.HEVC,
    /** Format of the videos' sound (see [AudioCodec]); CameraX recordings only. */
    val audioCodec: AudioCodec = AudioCodec.AAC,
    /** Video mode records 10-bit HDR (HLG) where the camera supports it ([VideoEncodingPolicy.hdrFor]). */
    val hdrVideo: Boolean = false,
    /** Video set to 60 fps drops to 30 fps in low light (see [LowLightFps]). */
    val optimizeFps: Boolean = false,
    /** Narrow the microphones toward the zoomed-in subject where the recording path allows it. */
    val audioZoom: Boolean = false,
    val recordAudio: Boolean = true,
    /** The microphone videos record with (see [MicChoice], applied by [MicPolicy]). */
    val microphone: MicChoice = MicChoice.AUTO,
    /** Loudness of a video's sound against the microphone's, in dB (see [MicLevel]); CameraX recordings only. */
    val micLevelDb: Int = MicLevel.DEFAULT_DB,
    val volumeKeyAction: VolumeKeyAction = VolumeKeyAction.SHUTTER,
    val scanQrCodes: Boolean = true,
    val doubleTapSwitch: Boolean = true,
    val lowLightSuggestion: Boolean = true,
    /** Portrait mode's simulated aperture (f-number, see [PortraitAperture]). */
    val portraitAperture: Float = PortraitAperture.DEFAULT,
    /** Portrait mode also saves the unprocessed photo (on by default). */
    val portraitKeepOriginal: Boolean = true,
    /** Portrait photos carry their depth map and unblurred photo as Dynamic Depth (see [DynamicDepth]), so galleries can change the blur; on by default. */
    val portraitSaveDepth: Boolean = true,
    /** Slow-motion capture rate (fps); the closest rate the camera offers is used (see [SlowMotion]). */
    val slowMotionFps: Int = SlowMotion.DEFAULT_FPS,
    /** Look of saved scans (Scan mode), the last one chosen in the review. */
    val scanFilter: ScanFilter = ScanFilter.AUTO,
    /** Zoom Enhance: AI-upscaled copies of 12 MP photos taken far past a lens (see [ZoomEnhance]). */
    val zoomEnhance: Boolean = false,
    val zoomEnhanceDetail: ZoomEnhanceDetail = ZoomEnhanceDetail.AUTO,
    val zoomEnhanceDenoise: ZoomEnhanceDenoise = ZoomEnhanceDenoise.AUTO,
    /** Astro mode's ISO, shutter, white balance, focus, frame count, gap and RAW setting. */
    val astro: AstroConfig = AstroConfig(),
    /** The first-launch setup was finished (or skipped) on this phone (see ui/onboarding). */
    val onboardingDone: Boolean = false,
    /** The setup's verdict on Zoom Enhance for this phone ([DeviceCheck.zoomEnhance]). */
    val zoomEnhanceSupport: FeatureSupport = FeatureSupport.UNKNOWN,
    /** A quiet notification lists what changed after an update (see [WhatsNew]); on by default. */
    val whatsNewNotifications: Boolean = true,
    /** Debug builds only: Night shots also save their frames and camera data (NightTestData); off by default. */
    val nightTestData: Boolean = false,
    /** Not a setting: what this phone's memory allows, filled in by the repository. */
    val limits: DeviceLimits = DeviceLimits(),
) {
    /** HDR is on and this phone can merge the frames: what the capture paths go by. */
    val hdrPhotoActive: Boolean
        get() = hdrPhoto && limits.hdr != FeatureLevel.OFF

    /** Likewise for the depth map in Portrait photos, which needs the depth network. */
    val portraitSaveDepthActive: Boolean
        get() = portraitSaveDepth && limits.portraitDepth != FeatureLevel.OFF

    /** Zoom Enhance is on and this phone can run it: what the capture paths go by. */
    val zoomEnhanceActive: Boolean
        get() = zoomEnhance && zoomEnhanceSupport != FeatureSupport.UNAVAILABLE

    /** Flash behavior for CameraX captures (Auto Night never fires the flash). */
    val effectiveFlashMode: FlashMode
        get() = when (lightMode) {
            LightMode.NONE, LightMode.AUTO_NIGHT_SIGHT, LightMode.TORCH -> FlashMode.OFF
            LightMode.AUTO_FLASH -> FlashMode.AUTO
            LightMode.FLASH -> FlashMode.ON
        }

    /** The video modes' light is on: their own "On", or a photo mode's Torch carried over. */
    val videoLightOn: Boolean
        get() = lightMode == LightMode.FLASH || lightMode == LightMode.TORCH
    // Which pipeline a shot uses (Auto Night, HDR, RAW, flash) is decided by ModeCapabilities.
}

/**
 * Simulated aperture for Portrait mode. Smaller f-numbers blur the background more;
 * the blur strength is relative to f/2.8 (the default).
 */
object PortraitAperture {
    val stops = listOf(1.4f, 1.8f, 2f, 2.8f, 4f, 5.6f, 8f, 11f, 16f)
    const val DEFAULT = 2.8f

    /** Closest offered stop (stored values are snapped so the slider always lines up). */
    fun nearest(fNumber: Float): Float = stops.minBy { kotlin.math.abs(it - fNumber) }

    /** Native blur strength: 1.0 at f/2.8, 2.0 at f/1.4, ~0.18 at f/16. */
    fun blurStrength(fNumber: Float): Float = DEFAULT / nearest(fNumber)

    fun label(fNumber: Float): String {
        val f = nearest(fNumber)
        val number = if (f % 1f == 0f) f.toInt().toString() else String.format(java.util.Locale.US, "%.1f", f)
        return "ƒ/$number"
    }
}

enum class TimerMode(val seconds: Int) {
    OFF(0), SEC_3(3), SEC_5(5), SEC_10(10);

    companion object {
        /** Options offered in the UI (SEC_5 is kept only so older saved values still load). */
        val selectable = listOf(OFF, SEC_3, SEC_10)
    }
}

enum class VideoFrameRate(val label: String, val fps: Int?) {
    AUTO("Auto", null), FPS_30("30 fps", 30), FPS_60("60 fps", 60)
}

/**
 * Video stabilization (Settings > Video > Stabilization). Persisted by name in the string key
 * video_stabilization_mode; builds up to 1.2.10 stored an on/off boolean (video_stabilization),
 * which [fromStored] still reads: on (or never set) -> STANDARD, off -> OFF.
 * [VideoStabilizationPolicy] turns it into the Camera2 mode each camera supports.
 */
enum class VideoStabilization(val label: String, val description: String) {
    OFF("Off", "No stabilization: the widest view, every movement shows"),
    STANDARD(
        "Standard",
        "Follows your movements smoothly, also when you pan while zoomed in. The viewfinder can look shakier than the video",
    ),
    STRONG("Strong", "The camera's strongest stabilization: smoothest, but crops more and can lag behind quick pans");

    companion object {
        /** The stored value, or the migrated legacy boolean when only that exists. */
        fun fromStored(stored: String?, legacyEnabled: Boolean?): VideoStabilization =
            stored?.let { s -> entries.firstOrNull { it.name == s } }
                // Test builds after 1.4.0: "Steady" was today's Standard, "Smooth pan" is part of it now.
                ?: STANDARD.takeIf { stored == "STEADY" || stored == "SMOOTH_PAN" }
                ?: if (legacyEnabled == false) OFF else STANDARD
    }
}

enum class VolumeKeyAction(val label: String) {
    SHUTTER("Shutter"), ZOOM("Zoom"), VOLUME("Volume")
}

/**
 * Flash setting (Photo). Names are persisted. In 1.1.0 and earlier AUTO_NIGHT_SIGHT meant auto
 * flash; UserPreferencesRepository migrates such stored values to AUTO_FLASH once.
 */
enum class LightMode(val label: String) {
    NONE("Off"),
    /** No flash; dark scenes are shot with the Night pipeline automatically. */
    AUTO_NIGHT_SIGHT("Auto Night"),
    AUTO_FLASH("Auto flash"),
    FLASH("On"),
    /** The light stays on in the viewfinder and through the shot; the flash doesn't fire. Never stored ([stored]). */
    TORCH("Torch");

    /** What the settings may keep: never Torch, so opening the camera doesn't turn the light on. [TorchReturn] picks what is stored instead. */
    val stored: LightMode get() = if (this == TORCH) NONE else this
}

/** Persisted by name. Builds before the settings cleanup also stored AUTO, which loads as OFF. */
enum class MacroMode {
    OFF, ON
}

/** Persisted by name; [label] is shared by the quick-settings sheet and SettingsActivity. */
enum class ResolutionMode(val label: String) {
    MP_12("12 MP (binned)"), MP_50("Full resolution")
}

/** Persisted by name; [label] is shared by the quick-settings sheet and SettingsActivity. */
enum class ImageSaveMode(val label: String) {
    JPEG("JPEG"), RAW_JPEG("RAW + JPEG")
}

enum class FlashMode {
    OFF, ON, AUTO
}

enum class GridMode(val label: String) {
    OFF("No grid"),
    GRID_3X3("3 x 3"),
    GRID_4X4("4 x 4"),
    GOLDEN_RATIO("Golden ratio")
}

enum class AspectRatio(val value: String) {
    RATIO_4_3("4:3"),
    RATIO_16_9("16:9"),
    RATIO_FULL("Full"),
    RATIO_1_1("1:1")
}

enum class VideoResolution(val value: String) {
    RES_1080P("1080p"),
    RES_4K("4K")
}
