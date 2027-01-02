package com.fearmikey.camera.ui.util

import androidx.annotation.StringRes
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.AppIcon
import com.fearmikey.camera.domain.model.AudioCodec
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CaptureProblem
import com.fearmikey.camera.domain.model.CaptureProblemException
import com.fearmikey.camera.domain.model.CardProblem
import com.fearmikey.camera.domain.model.CodeFormat
import com.fearmikey.camera.domain.model.CodePayload
import com.fearmikey.camera.domain.model.ConnectedMics
import com.fearmikey.camera.domain.model.DeviceCheckStep
import com.fearmikey.camera.domain.model.FocusLightMode
import com.fearmikey.camera.domain.model.GridMode
import com.fearmikey.camera.domain.model.ImageSaveMode
import com.fearmikey.camera.domain.model.LightMode
import com.fearmikey.camera.domain.model.MicChoice
import com.fearmikey.camera.domain.model.MicPolicy
import com.fearmikey.camera.domain.model.MicUse
import com.fearmikey.camera.domain.model.ResolutionMode
import com.fearmikey.camera.domain.model.SaveStorage
import com.fearmikey.camera.domain.model.ScanFilter
import com.fearmikey.camera.domain.model.ScanShots
import com.fearmikey.camera.domain.model.ShotVerdict
import com.fearmikey.camera.domain.model.SoundWarning
import com.fearmikey.camera.domain.model.VideoCodec
import com.fearmikey.camera.domain.model.VideoFrameRate
import com.fearmikey.camera.domain.model.VideoStabilization
import com.fearmikey.camera.domain.model.VolumeKeyAction
import com.fearmikey.camera.domain.model.ZoomEnhanceDetail

// What the settings, modes and problems of the domain layer are called on screen. The domain code
// itself has no words, so it stays free of Android types and the names can be translated.

@get:StringRes
val AppIcon.labelRes: Int
    get() = when (this) {
        AppIcon.ORIGINAL -> R.string.app_icon_original
        AppIcon.NIGHT -> R.string.app_icon_night
        AppIcon.AMBER -> R.string.app_icon_amber
        AppIcon.PAPER -> R.string.app_icon_paper
        AppIcon.LENS_BARREL -> R.string.app_icon_lens_barrel
        AppIcon.GLASS_GLOW -> R.string.app_icon_glass_glow
        AppIcon.COATED -> R.string.app_icon_coated
        AppIcon.SOFT -> R.string.app_icon_soft
    }

@get:StringRes
val CameraMode.labelRes: Int
    get() = when (this) {
        CameraMode.PHOTO -> R.string.mode_photo
        CameraMode.VIDEO -> R.string.mode_video
        CameraMode.NIGHT_SIGHT -> R.string.mode_night
        CameraMode.SLOW_MO -> R.string.mode_slow_motion
        CameraMode.PORTRAIT -> R.string.mode_portrait
        CameraMode.PANORAMA -> R.string.mode_panorama
        CameraMode.SCAN -> R.string.mode_page_scan
        CameraMode.LONG_EXPOSURE -> R.string.mode_long_exposure
        CameraMode.TIME_LAPSE -> R.string.mode_time_lapse
        CameraMode.ASTRO -> R.string.mode_astro
    }

@get:StringRes
val MicChoice.labelRes: Int
    get() = when (this) {
        MicChoice.AUTO -> R.string.mic_auto
        MicChoice.PHONE -> R.string.mic_phone
        MicChoice.BLUETOOTH -> R.string.mic_bluetooth
    }

/** The second line under the name, in the settings. */
@get:StringRes
val MicChoice.descriptionRes: Int
    get() = when (this) {
        MicChoice.AUTO -> R.string.mic_auto_description
        MicChoice.PHONE -> R.string.mic_phone_description
        MicChoice.BLUETOOTH -> R.string.mic_bluetooth_description
    }

@get:StringRes
val ScanShots.labelRes: Int
    get() = when (this) {
        ScanShots.SINGLE -> R.string.scan_shots_single
        ScanShots.MULTI -> R.string.scan_shots_multi
    }

@get:StringRes
val FocusLightMode.labelRes: Int
    get() = when (this) {
        FocusLightMode.OFF -> R.string.option_off
        FocusLightMode.WITH_FLASH -> R.string.focus_light_with_flash
        FocusLightMode.ALWAYS -> R.string.focus_light_always
    }

/** The second line under the name, in the settings. */
@get:StringRes
val FocusLightMode.descriptionRes: Int
    get() = when (this) {
        FocusLightMode.OFF -> R.string.focus_light_off_description
        FocusLightMode.WITH_FLASH -> R.string.focus_light_with_flash_description
        FocusLightMode.ALWAYS -> R.string.focus_light_always_description
    }

@get:StringRes
val DeviceCheckStep.labelRes: Int
    get() = when (this) {
        DeviceCheckStep.CAMERA -> R.string.check_step_camera
        DeviceCheckStep.ZOOM_ENHANCE -> R.string.check_step_zoom_enhance
    }

@get:StringRes
val SaveStorage.labelRes: Int
    get() = when (this) {
        SaveStorage.PHONE -> R.string.storage_phone
        SaveStorage.SD_CARD -> R.string.storage_sd_card
    }

@get:StringRes
val CardProblem.messageRes: Int
    get() = when (this) {
        CardProblem.MISSING -> R.string.card_missing
        CardProblem.READ_ONLY -> R.string.card_read_only
        CardProblem.FULL -> R.string.card_full
        CardProblem.FAILED -> R.string.card_failed
    }

@get:StringRes
val ScanFilter.labelRes: Int
    get() = when (this) {
        ScanFilter.AUTO -> R.string.option_auto
        ScanFilter.GRAYSCALE -> R.string.scan_filter_grayscale
        ScanFilter.BLACK_WHITE -> R.string.scan_filter_black_white
        ScanFilter.ORIGINAL -> R.string.scan_filter_original
    }

@get:StringRes
val CodeFormat.labelRes: Int
    get() = when (this) {
        CodeFormat.QR_CODE -> R.string.code_format_qr
        CodeFormat.EAN_13 -> R.string.code_format_ean_13
        CodeFormat.EAN_8 -> R.string.code_format_ean_8
        CodeFormat.UPC_A -> R.string.code_format_upc_a
        CodeFormat.UPC_E -> R.string.code_format_upc_e
        CodeFormat.BARCODE -> R.string.code_format_barcode
    }

@get:StringRes
val CodePayload.WifiSecurity.labelRes: Int
    get() = when (this) {
        CodePayload.WifiSecurity.OPEN -> R.string.wifi_security_open
        CodePayload.WifiSecurity.WEP -> R.string.wifi_security_wep
        CodePayload.WifiSecurity.WPA -> R.string.wifi_security_wpa
        CodePayload.WifiSecurity.SAE -> R.string.wifi_security_wpa3
        CodePayload.WifiSecurity.ENTERPRISE -> R.string.wifi_security_enterprise
    }

@get:StringRes
val VideoFrameRate.labelRes: Int
    get() = when (this) {
        VideoFrameRate.AUTO -> R.string.option_auto
        VideoFrameRate.FPS_30 -> R.string.frame_rate_30
        VideoFrameRate.FPS_60 -> R.string.frame_rate_60
    }

@get:StringRes
val VideoStabilization.labelRes: Int
    get() = when (this) {
        VideoStabilization.OFF -> R.string.option_off
        VideoStabilization.STANDARD -> R.string.stabilization_standard
        VideoStabilization.STRONG -> R.string.stabilization_strong
    }

/** The second line under the name, in the settings. */
@get:StringRes
val VideoStabilization.descriptionRes: Int
    get() = when (this) {
        VideoStabilization.OFF -> R.string.stabilization_off_description
        VideoStabilization.STANDARD -> R.string.stabilization_standard_description
        VideoStabilization.STRONG -> R.string.stabilization_strong_description
    }

@get:StringRes
val VolumeKeyAction.labelRes: Int
    get() = when (this) {
        VolumeKeyAction.SHUTTER -> R.string.volume_key_shutter
        VolumeKeyAction.ZOOM -> R.string.volume_key_zoom
        VolumeKeyAction.VOLUME -> R.string.volume_key_volume
    }

@get:StringRes
val LightMode.labelRes: Int
    get() = when (this) {
        LightMode.NONE -> R.string.option_off
        LightMode.AUTO_NIGHT_SIGHT -> R.string.light_auto_night
        LightMode.AUTO_FLASH -> R.string.light_auto_flash
        LightMode.FLASH -> R.string.option_on
        LightMode.TORCH -> R.string.light_torch
    }

@get:StringRes
val ResolutionMode.labelRes: Int
    get() = when (this) {
        ResolutionMode.MP_12 -> R.string.resolution_12mp
        ResolutionMode.MP_50 -> R.string.resolution_full
    }

@get:StringRes
val ImageSaveMode.labelRes: Int
    get() = when (this) {
        ImageSaveMode.JPEG -> R.string.format_jpeg
        ImageSaveMode.RAW_JPEG -> R.string.format_raw_jpeg
    }

@get:StringRes
val GridMode.labelRes: Int
    get() = when (this) {
        GridMode.OFF -> R.string.grid_off
        GridMode.GRID_3X3 -> R.string.grid_3x3
        GridMode.GRID_4X4 -> R.string.grid_4x4
        GridMode.GOLDEN_RATIO -> R.string.grid_golden_ratio
    }

@get:StringRes
val VideoCodec.labelRes: Int
    get() = when (this) {
        VideoCodec.H264 -> R.string.video_codec_h264
        VideoCodec.HEVC -> R.string.video_codec_hevc
        VideoCodec.AV1 -> R.string.video_codec_av1
    }

@get:StringRes
val AudioCodec.labelRes: Int
    get() = when (this) {
        AudioCodec.AAC -> R.string.audio_codec_aac
        AudioCodec.OPUS -> R.string.audio_codec_opus
    }

/** The second line under the name, in the settings. */
@get:StringRes
val VideoCodec.descriptionRes: Int
    get() = when (this) {
        VideoCodec.H264 -> R.string.video_codec_h264_description
        VideoCodec.HEVC -> R.string.video_codec_hevc_description
        VideoCodec.AV1 -> R.string.video_codec_av1_description
    }

/** The second line under the name, in the settings. */
@get:StringRes
val AudioCodec.descriptionRes: Int
    get() = when (this) {
        AudioCodec.AAC -> R.string.audio_codec_aac_description
        AudioCodec.OPUS -> R.string.audio_codec_opus_description
    }

@get:StringRes
val ZoomEnhanceDetail.labelRes: Int
    get() = when (this) {
        ZoomEnhanceDetail.AUTO -> R.string.option_auto
        ZoomEnhanceDetail.FAST -> R.string.detail_fast
        ZoomEnhanceDetail.BALANCED -> R.string.detail_balanced
        ZoomEnhanceDetail.MAX -> R.string.detail_max
    }

@get:StringRes
val CaptureProblem.messageRes: Int
    get() = when (this) {
        CaptureProblem.NO_CAMERA -> R.string.problem_no_camera
        CaptureProblem.CAMERA_NOT_OPENED -> R.string.problem_camera_not_opened
        CaptureProblem.SLOW_MOTION_FRONT -> R.string.slow_motion_not_on_front
        CaptureProblem.SLOW_MOTION_UNSUPPORTED -> R.string.problem_slow_motion_unsupported
        CaptureProblem.VIDEO_NOT_CREATED -> R.string.problem_video_not_created
        CaptureProblem.VIDEO_EMPTY -> R.string.problem_video_empty
        CaptureProblem.VIDEO_TOO_SHORT -> R.string.problem_video_too_short
        CaptureProblem.VIDEO_NOT_SAVED -> R.string.problem_video_not_saved
        CaptureProblem.VIDEO_SIZE_LIMIT -> R.string.problem_video_size_limit
        CaptureProblem.RECORDING_FAILED -> R.string.problem_recording_failed_code
        CaptureProblem.ASTRO_CAMERA_TAKEN -> R.string.problem_astro_camera_taken
        CaptureProblem.ASTRO_CAMERA_ERROR -> R.string.problem_astro_camera_error
        CaptureProblem.ASTRO_FORMATS_REFUSED -> R.string.problem_astro_formats_refused
        CaptureProblem.ASTRO_LONG_EXPOSURE_REFUSED -> R.string.problem_astro_long_exposure_refused
        CaptureProblem.ASTRO_FRAMES_FAILED -> R.string.problem_astro_frames_failed
        CaptureProblem.ASTRO_FRAME_MISSING -> R.string.problem_astro_frame_missing
        CaptureProblem.ASTRO_FRAME_NOT_SAVED -> R.string.problem_astro_frame_not_saved
        CaptureProblem.PANORAMA_TOO_SHORT -> R.string.problem_panorama_too_short
    }

/** What became of a close-up that can't be used. */
@get:StringRes
val ShotVerdict.hintRes: Int
    get() = when (this) {
        ShotVerdict.NO_MATCH -> R.string.scan_shot_no_match
        ShotVerdict.BLURRED -> R.string.scan_shot_blurred
        ShotVerdict.TOO_FAR -> R.string.scan_shot_too_far
        ShotVerdict.FAILED -> R.string.scan_shot_failed
        ShotVerdict.MATCHED -> R.string.scan_added
    }

@get:StringRes
val SoundWarning.messageRes: Int?
    get() = when (this) {
        SoundWarning.NONE -> null
        SoundWarning.LEVEL_TOO_HIGH -> R.string.sound_level_too_high
        SoundWarning.INPUT_CLIPPED -> R.string.sound_input_clipped
    }

/** The microphone setting's second line: the choice, and what it means with the microphones connected now. */
fun micStatusText(choice: MicChoice, connected: ConnectedMics): UiText {
    val use = MicPolicy.use(choice, connected)
    return UiText.of(
        when {
            choice == MicChoice.PHONE -> R.string.mic_phone
            use == MicUse.BLUETOOTH -> R.string.mic_status_bluetooth
            choice == MicChoice.BLUETOOTH && use == MicUse.WIRED -> R.string.mic_status_bluetooth_missing_wired
            choice == MicChoice.BLUETOOTH -> R.string.mic_status_bluetooth_missing_phone
            use == MicUse.WIRED -> R.string.mic_status_auto_wired
            connected.bluetooth -> R.string.mic_status_auto_phone
            else -> R.string.mic_auto
        }
    )
}

/**
 * What to tell the user about [error]: the app's own words where it knows the problem, else Android's
 * message as it came (usually English), else [fallback].
 */
fun errorText(error: Throwable, @StringRes fallback: Int): UiText = when (error) {
    is CaptureProblemException -> UiText.of(error.problem.messageRes, *error.args.toTypedArray())
    else -> error.message?.let(UiText::raw) ?: UiText.of(fallback)
}
