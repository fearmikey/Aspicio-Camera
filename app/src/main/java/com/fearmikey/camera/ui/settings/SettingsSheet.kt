package com.fearmikey.camera.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.*
import com.fearmikey.camera.ui.camera.TextBadge
import com.fearmikey.camera.ui.theme.ViewfinderTheme
import com.fearmikey.camera.ui.util.decibelText
import com.fearmikey.camera.ui.util.labelRes
import com.fearmikey.camera.ui.util.numberText
import com.fearmikey.camera.ui.util.text

/** Translucent near-black sheet: the viewfinder stays faintly visible behind it. */
private val SheetColor = Color(0xFF0B0B0C).copy(alpha = 0.92f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    userPreferences: UserPreferences,
    /** What the current mode and camera support; rows that wouldn't apply are not shown. */
    modeCaps: ModeCapabilities,
    onDismiss: () -> Unit,
    onAspectRatioChange: (AspectRatio) -> Unit,
    onTimerChange: (TimerMode) -> Unit,
    onLightModeChange: (LightMode) -> Unit,
    onMacroFocusChange: (MacroMode) -> Unit,
    onZoomEnhanceToggle: (Boolean) -> Unit,
    onResolutionChange: (ResolutionMode) -> Unit,
    onSaveModeChange: (ImageSaveMode) -> Unit,
    onVideoResolutionChange: (VideoResolution) -> Unit,
    onVideoStabilizationChange: (VideoStabilization) -> Unit,
    onVideoFrameRateChange: (VideoFrameRate) -> Unit,
    onHdrToggle: (Boolean) -> Unit,
    onMicLevelChange: (Int) -> Unit,
    onGridModeChange: (GridMode) -> Unit,
    onLevelerToggle: () -> Unit,
    onLocationTaggingToggle: () -> Unit,
    onFullSettingsClick: () -> Unit,
    /** Video resolutions the open camera offers 60 fps at; null = unknown. */
    fps60Resolutions: Set<VideoResolution>? = null,
    videoResolutions: Set<VideoResolution>? = null,
) {
    // Always dark, like the rest of the camera screen (accent still follows Material You).
    ViewfinderTheme {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Opens at its full height: the half-height stop left a few rows in a small scrolling
        // window, and dragging up scrolled them instead of raising the sheet.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = SheetColor,
        contentColor = Color.White,
        scrimColor = Color.Black.copy(alpha = 0.25f),
        tonalElevation = 0.dp,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Color.White.copy(alpha = 0.45f)) },
    ) {
        SettingsSheetContent(
            userPreferences, modeCaps,
            onAspectRatioChange, onTimerChange, onLightModeChange, onMacroFocusChange, onZoomEnhanceToggle,
            onResolutionChange, onSaveModeChange, onVideoResolutionChange, onVideoStabilizationChange,
            onVideoFrameRateChange, onHdrToggle, onMicLevelChange,
            onGridModeChange, onLevelerToggle, onLocationTaggingToggle,
            onFullSettingsClick, fps60Resolutions, videoResolutions,
        )
    }
    }
}

@Composable
fun SettingsSheetContent(
    userPreferences: UserPreferences,
    modeCaps: ModeCapabilities,
    onAspectRatioChange: (AspectRatio) -> Unit,
    onTimerChange: (TimerMode) -> Unit,
    onLightModeChange: (LightMode) -> Unit,
    onMacroFocusChange: (MacroMode) -> Unit,
    onZoomEnhanceToggle: (Boolean) -> Unit,
    onResolutionChange: (ResolutionMode) -> Unit,
    onSaveModeChange: (ImageSaveMode) -> Unit,
    onVideoResolutionChange: (VideoResolution) -> Unit,
    onVideoStabilizationChange: (VideoStabilization) -> Unit,
    onVideoFrameRateChange: (VideoFrameRate) -> Unit,
    onHdrToggle: (Boolean) -> Unit,
    onMicLevelChange: (Int) -> Unit,
    onGridModeChange: (GridMode) -> Unit,
    onLevelerToggle: () -> Unit,
    onLocationTaggingToggle: () -> Unit,
    onFullSettingsClick: () -> Unit,
    fps60Resolutions: Set<VideoResolution>? = null,
    videoResolutions: Set<VideoResolution>? = null,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val allSettings = stringResource(R.string.all_settings)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 32.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.sheet_title, stringResource(modeCaps.mode.labelRes)),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.weight(1f, fill = false),
            )
            Box(
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(width = 52.dp, height = 40.dp)
                    .clip(CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                    .semantics { contentDescription = allSettings; role = Role.Button }
                    .clickable(onClick = onFullSettingsClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.MoreHoriz, contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }

        // Slow motion / Time lapse have only a few settings: one page, no tabs.
        val singlePage = modeCaps.isVideo && !modeCaps.showsVideoQualitySettings
        if (singlePage) {
            Spacer(modifier = Modifier.height(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(RowGap)) {
                VideoSettings(
                    userPreferences = userPreferences,
                    modeCaps = modeCaps,
                    onLightModeChange = onLightModeChange,
                    onVideoResolutionChange = onVideoResolutionChange,
                    onVideoStabilizationChange = onVideoStabilizationChange,
                    onVideoFrameRateChange = onVideoFrameRateChange,
                    fps60Resolutions = fps60Resolutions, videoResolutions = videoResolutions,
                )
                MoreSettings(
                    userPreferences = userPreferences,
                    modeCaps = modeCaps,
                    onResolutionChange = onResolutionChange,
                    onSaveModeChange = onSaveModeChange,
                    onHdrToggle = onHdrToggle,
                    onMicLevelChange = onMicLevelChange,
                    onGridModeChange = onGridModeChange,
                    onLevelerToggle = onLevelerToggle,
                    onLocationTaggingToggle = onLocationTaggingToggle,
                )
                Text(
                    stringResource(R.string.sheet_no_sound, stringResource(modeCaps.mode.labelRes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.6f),
                )
            }
        } else {
        Spacer(modifier = Modifier.height(20.dp))
        TabSwitcher(selectedTab, listOf(stringResource(R.string.group_general), stringResource(R.string.sheet_more))) { selectedTab = it }
        Spacer(modifier = Modifier.height(24.dp))

        when {
            selectedTab == 1 -> MoreSettings(
                userPreferences = userPreferences,
                modeCaps = modeCaps,
                onResolutionChange = onResolutionChange,
                onSaveModeChange = onSaveModeChange,
                onHdrToggle = onHdrToggle,
                onMicLevelChange = onMicLevelChange,
                onGridModeChange = onGridModeChange,
                onLevelerToggle = onLevelerToggle,
                onLocationTaggingToggle = onLocationTaggingToggle,
            )
            modeCaps.isVideo -> VideoSettings(
                userPreferences = userPreferences,
                modeCaps = modeCaps,
                onLightModeChange = onLightModeChange,
                onVideoResolutionChange = onVideoResolutionChange,
                onVideoStabilizationChange = onVideoStabilizationChange,
                onVideoFrameRateChange = onVideoFrameRateChange,
                fps60Resolutions = fps60Resolutions, videoResolutions = videoResolutions,
            )
            else -> PhotoSettings(
                userPreferences = userPreferences,
                modeCaps = modeCaps,
                onAspectRatioChange = onAspectRatioChange,
                onTimerChange = onTimerChange,
                onLightModeChange = onLightModeChange,
                onMacroFocusChange = onMacroFocusChange,
                onZoomEnhanceToggle = onZoomEnhanceToggle,
            )
        }
        }
    }
}

/** Two side-by-side tabs: the selected one is an accent pill, the other a dark rounded box. */
@Composable
private fun TabSwitcher(selected: Int, labels: List<String>, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        labels.forEachIndexed { i, label ->
            val isSelected = selected == i
            val corner by animateDpAsState(if (isSelected) 20.dp else 12.dp, tween(200), label = "tabCorner")
            val container by animateColorAsState(
                if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                tween(200), label = "tabBg"
            )
            val content by animateColorAsState(
                if (isSelected) MaterialTheme.colorScheme.onPrimary else Color.White,
                tween(200), label = "tabFg"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(corner))
                    .background(container)
                    .semantics { this.selected = isSelected; role = Role.Tab }
                    .clickable { onSelect(i) },
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = content, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
fun PhotoSettings(
    userPreferences: UserPreferences,
    modeCaps: ModeCapabilities,
    onAspectRatioChange: (AspectRatio) -> Unit,
    onTimerChange: (TimerMode) -> Unit,
    onLightModeChange: (LightMode) -> Unit,
    onMacroFocusChange: (MacroMode) -> Unit,
    onZoomEnhanceToggle: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(RowGap)) {
        val lightMode = modeCaps.effectiveLightMode
        if (lightMode != null) {
            SettingRowWithIcons(
                label = stringResource(R.string.flash),
                value = stringResource(lightMode.labelRes),
                caption = when (lightMode) {
                    LightMode.AUTO_NIGHT_SIGHT -> stringResource(R.string.flash_auto_night_note)
                    LightMode.TORCH -> stringResource(R.string.flash_torch_note)
                    else -> null
                },
                currentValue = lightMode,
                options = modeCaps.lightModes,
                onOptionSelected = onLightModeChange,
                optionDescription = { stringResource(it.labelRes) },
                iconProvider = { mode, tint, _ ->
                    val icon = when (mode) {
                        LightMode.NONE -> Icons.Default.FlashOff
                        LightMode.AUTO_NIGHT_SIGHT -> Icons.Default.NightsStay
                        LightMode.AUTO_FLASH -> Icons.Default.FlashAuto
                        LightMode.FLASH -> Icons.Default.FlashOn
                        LightMode.TORCH -> Icons.Default.FlashlightOn
                    }
                    OptionIcon(icon, tint)
                }
            )
        }
        if (modeCaps.supportsTimer) {
            SettingRowWithIcons(
                label = stringResource(R.string.timer),
                value = if (userPreferences.timer == TimerMode.OFF) stringResource(R.string.option_off) else pluralStringResource(R.plurals.seconds, userPreferences.timer.seconds, userPreferences.timer.seconds),
                currentValue = userPreferences.timer,
                options = TimerMode.selectable,
                onOptionSelected = onTimerChange,
                optionDescription = { if (it == TimerMode.OFF) stringResource(R.string.timer_off) else pluralStringResource(R.plurals.timer_option, it.seconds, it.seconds) },
                iconProvider = { mode, tint, _ ->
                    when (mode) {
                        TimerMode.OFF -> OptionIcon(Icons.Default.TimerOff, tint)
                        TimerMode.SEC_3 -> OptionIcon(Icons.Default.Timer3, tint)
                        TimerMode.SEC_10 -> OptionIcon(Icons.Default.Timer10, tint)
                        else -> Text(numberText(mode.seconds), color = tint, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            )
        }
        if (modeCaps.showsMacro) {
            SettingRowWithIcons(
                label = stringResource(R.string.macro_focus),
                value = if (userPreferences.macroFocus == MacroMode.ON) stringResource(R.string.option_on) else stringResource(R.string.option_off),
                caption = if (userPreferences.macroFocus == MacroMode.ON) stringResource(R.string.macro_note) else null,
                currentValue = userPreferences.macroFocus,
                options = MacroMode.entries,
                onOptionSelected = onMacroFocusChange,
                optionDescription = { if (it == MacroMode.ON) stringResource(R.string.macro_on) else stringResource(R.string.macro_off) },
                iconProvider = { mode, tint, _ ->
                    OptionIcon(if (mode == MacroMode.ON) Icons.Default.LocalFlorist else Icons.Default.Block, tint)
                }
            )
        }
        SettingRowWithIcons(
            label = stringResource(R.string.ratio),
            value = when (userPreferences.aspectRatio) {
                AspectRatio.RATIO_4_3 -> stringResource(R.string.ratio_4_3)
                AspectRatio.RATIO_16_9 -> stringResource(R.string.ratio_16_9)
                AspectRatio.RATIO_FULL -> stringResource(R.string.ratio_full)
                AspectRatio.RATIO_1_1 -> stringResource(R.string.ratio_1_1)
            },
            currentValue = userPreferences.aspectRatio,
            options = AspectRatio.entries,
            onOptionSelected = onAspectRatioChange,
            optionDescription = {
                when (it) {
                    AspectRatio.RATIO_FULL -> stringResource(R.string.ratio_full)
                    AspectRatio.RATIO_1_1 -> stringResource(R.string.ratio_1_1)
                    else -> it.value
                }
            },
            iconProvider = { ratio, tint, _ ->
                when (ratio) {
                    AspectRatio.RATIO_4_3 -> RatioGlyph(16.dp, 21.dp, tint)
                    AspectRatio.RATIO_16_9 -> RatioGlyph(12.dp, 21.dp, tint)
                    AspectRatio.RATIO_FULL -> OptionIcon(Icons.Default.CropFree, tint)
                    AspectRatio.RATIO_1_1 -> RatioGlyph(18.dp, 18.dp, tint)
                }
            }
        )
        if (modeCaps.showsZoomEnhance) {
            ToggleIconRow(
                label = stringResource(R.string.zoom_enhance),
                checked = userPreferences.zoomEnhance,
                offIcon = Icons.Default.Block,
                onIcon = Icons.Default.AutoAwesome,
                caption = when {
                    !userPreferences.zoomEnhance -> null
                    userPreferences.resolution != ResolutionMode.MP_12 -> stringResource(R.string.zoom_enhance_only_12mp)
                    userPreferences.saveMode == ImageSaveMode.RAW_JPEG -> stringResource(R.string.not_with_raw)
                    !modeCaps.zoomEnhanceApplies -> stringResource(R.string.not_with_hdr)
                    else -> stringResource(R.string.zoom_enhance_note)
                },
                onCheckedChange = onZoomEnhanceToggle,
            )
        }
    }
}

@Composable
fun VideoSettings(
    userPreferences: UserPreferences,
    modeCaps: ModeCapabilities,
    onLightModeChange: (LightMode) -> Unit,
    onVideoResolutionChange: (VideoResolution) -> Unit,
    onVideoStabilizationChange: (VideoStabilization) -> Unit,
    onVideoFrameRateChange: (VideoFrameRate) -> Unit,
    fps60Resolutions: Set<VideoResolution>? = null,
    videoResolutions: Set<VideoResolution>? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(RowGap)) {
        if (modeCaps.effectiveLightMode != null) {
            val torchOn = modeCaps.effectiveLightMode == LightMode.FLASH
            ToggleIconRow(
                label = stringResource(R.string.flash),
                checked = torchOn,
                offIcon = Icons.Default.FlashOff,
                onIcon = Icons.Default.FlashOn,
                onCheckedChange = { on -> onLightModeChange(if (on) LightMode.FLASH else LightMode.NONE) },
            )
        }
        if (modeCaps.showsVideoQualitySettings) {
            val resolution = VideoStreamPolicy.recordedResolution(videoResolutions, userPreferences.videoResolution)
            SettingRowWithIcons(
                label = stringResource(R.string.resolution),
                value = if (resolution == VideoResolution.RES_4K) stringResource(R.string.resolution_4k) else stringResource(R.string.resolution_1080p),
                caption = if (videoResolutions != null && VideoResolution.RES_4K !in videoResolutions) stringResource(R.string.no_4k) else null,
                currentValue = resolution,
                options = VideoResolution.entries.filter { videoResolutions == null || it in videoResolutions },
                onOptionSelected = onVideoResolutionChange,
                optionDescription = { it.value },
                iconProvider = { res, tint, container ->
                    TextBadge(listOf(if (res == VideoResolution.RES_4K) "4K" else "FHD"), color = tint, contentColor = container)
                }
            )
            val offers60 = VideoStreamPolicy.offers60(fps60Resolutions, resolution)
            val shownRate = VideoStreamPolicy.shownFrameRate(userPreferences.videoFrameRate, offers60)
            SettingRowWithIcons(
                label = stringResource(R.string.frame_rate),
                value = shownRate.fps?.let { numberText(it) } ?: stringResource(R.string.option_auto),
                caption = when {
                    offers60 -> null
                    fps60Resolutions.isNullOrEmpty() -> stringResource(R.string.no_60fps)
                    else -> stringResource(R.string.only_60fps_at, fps60Resolutions.first().value)
                },
                currentValue = shownRate,
                options = VideoStreamPolicy.frameRates(offers60),
                onOptionSelected = onVideoFrameRateChange,
                optionDescription = { stringResource(it.labelRes) },
                iconProvider = { rate, tint, _ ->
                    if (rate.fps == null) {
                        OptionIcon(Icons.Default.HdrAuto, tint)
                    } else {
                        Text(numberText(rate.fps), color = tint, fontWeight = FontWeight.Black, fontSize = 15.sp)
                    }
                }
            )
            SettingRowWithIcons(
                label = stringResource(R.string.stabilization),
                value = stringResource(userPreferences.videoStabilization.labelRes),
                currentValue = userPreferences.videoStabilization,
                options = VideoStabilization.entries,
                onOptionSelected = onVideoStabilizationChange,
                optionDescription = { stringResource(it.labelRes) },
                iconProvider = { mode, tint, _ ->
                    when (mode) {
                        VideoStabilization.OFF -> OptionIcon(Icons.Default.Block, tint)
                        VideoStabilization.STANDARD -> OptionIcon(Icons.Default.VideoStable, tint)
                        VideoStabilization.STRONG -> Text("Max", color = tint, fontWeight = FontWeight.Black, fontSize = 13.sp)
                    }
                }
            )
        }
    }
}

@Composable
fun MoreSettings(
    userPreferences: UserPreferences,
    modeCaps: ModeCapabilities,
    onResolutionChange: (ResolutionMode) -> Unit,
    onSaveModeChange: (ImageSaveMode) -> Unit,
    onHdrToggle: (Boolean) -> Unit,
    onMicLevelChange: (Int) -> Unit,
    onGridModeChange: (GridMode) -> Unit,
    onLevelerToggle: () -> Unit,
    onLocationTaggingToggle: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(RowGap)) {
        if (modeCaps.showsMicLevel) {
            MicLevelRow(userPreferences.micLevelDb, applies = modeCaps.micLevelApplies, onChange = onMicLevelChange)
        }
        if (modeCaps.showsPhotoOutputSettings) {
            SettingRowWithIcons(
                label = stringResource(R.string.resolution),
                // Same badges as the top-bar chip.
                value = if (userPreferences.resolution == ResolutionMode.MP_12) stringResource(R.string.resolution_12mp_short) else stringResource(R.string.resolution_full),
                currentValue = userPreferences.resolution,
                options = ResolutionMode.entries,
                onOptionSelected = onResolutionChange,
                optionDescription = { stringResource(it.labelRes) },
                iconProvider = { res, tint, container ->
                    TextBadge(
                        if (res == ResolutionMode.MP_12) listOf("12", "MP") else listOf("MAX"),
                        color = tint, contentColor = container,
                    )
                }
            )
            SettingRowWithIcons(
                label = stringResource(R.string.file_format),
                value = if (userPreferences.saveMode == ImageSaveMode.JPEG) stringResource(R.string.format_jpeg_only) else stringResource(R.string.format_raw_jpeg),
                currentValue = userPreferences.saveMode,
                options = ImageSaveMode.entries,
                onOptionSelected = onSaveModeChange,
                optionDescription = { stringResource(it.labelRes) },
                iconProvider = { mode, tint, container ->
                    TextBadge(listOf(if (mode == ImageSaveMode.JPEG) "JPG" else "RAW"), color = tint, contentColor = container)
                }
            )
            ToggleIconRow(
                label = stringResource(R.string.hdr),
                checked = userPreferences.hdrPhotoActive,
                enabled = userPreferences.limits.hdr != FeatureLevel.OFF,
                offIcon = Icons.Default.HdrOff,
                onIcon = Icons.Default.HdrOn,
                caption = when {
                    userPreferences.limits.hdr == FeatureLevel.OFF -> stringResource(R.string.hdr_needs_memory)
                    !userPreferences.hdrPhoto -> null
                    userPreferences.saveMode == ImageSaveMode.RAW_JPEG -> stringResource(R.string.not_with_raw)
                    modeCaps.hdrPausedByFlash ->
                        if (modeCaps.torchOn) stringResource(R.string.not_with_torch) else stringResource(R.string.not_with_flash)
                    userPreferences.limits.hdr == FeatureLevel.LIGHT -> stringResource(R.string.hdr_4mp)
                    else -> null
                },
                onCheckedChange = onHdrToggle,
            )
        }
        SettingRowWithIcons(
            label = stringResource(R.string.grid),
            value = stringResource(userPreferences.gridMode.labelRes),
            currentValue = userPreferences.gridMode,
            options = GridMode.entries,
            onOptionSelected = onGridModeChange,
            optionDescription = { stringResource(it.labelRes) },
            iconProvider = { mode, tint, _ ->
                when (mode) {
                    GridMode.OFF -> OptionIcon(Icons.Default.GridOff, tint)
                    GridMode.GRID_3X3 -> OptionIcon(Icons.Default.Grid3x3, tint)
                    GridMode.GRID_4X4 -> OptionIcon(Icons.Default.Grid4x4, tint)
                    GridMode.GOLDEN_RATIO -> Text("φ", color = tint, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
            }
        )
        ToggleIconRow(
            label = stringResource(R.string.framing_hints),
            checked = userPreferences.showLeveler,
            offIcon = Icons.Default.Block,
            onIcon = Icons.Default.Straighten,
            caption = stringResource(R.string.framing_hints_note),
            onCheckedChange = { onLevelerToggle() },
        )
        ToggleIconRow(
            label = stringResource(R.string.save_location),
            checked = userPreferences.locationTagging,
            offIcon = Icons.Default.LocationOff,
            onIcon = Icons.Default.LocationOn,
            onCheckedChange = { onLocationTaggingToggle() },
        )
    }
}

private val RowGap = 14.dp
private val OptionSize = 40.dp

/**
 * One setting: a small label with the current value in large accent text on the left, and
 * one button per option on the right (dark rounded squares; the selected one is an accent
 * circle). [iconProvider] draws an option's glyph given (option, content color, container color).
 */
@Composable
fun <T> SettingRowWithIcons(
    label: String,
    value: String,
    currentValue: T,
    options: List<T>,
    onOptionSelected: (T) -> Unit,
    optionDescription: @Composable (T) -> String,
    caption: String? = null,
    enabled: Boolean = true,
    iconProvider: @Composable (T, Color, Color) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = Color.White)
            // A long word in the large size would break in the middle next to five options.
            val longWord = value.split(' ').any { it.length > 8 }
            Text(
                value,
                style = if (longWord) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            caption?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.6f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.alpha(if (enabled) 1f else 0.4f)) {
            options.forEach { option ->
                OptionButton(
                    selected = option == currentValue,
                    enabled = enabled,
                    description = optionDescription(option),
                    onClick = { onOptionSelected(option) },
                ) { content, container -> iconProvider(option, content, container) }
            }
        }
    }
}

/** Off/On setting drawn with two icon buttons. */
@Composable
private fun ToggleIconRow(
    label: String,
    checked: Boolean,
    offIcon: ImageVector,
    onIcon: ImageVector,
    onCheckedChange: (Boolean) -> Unit,
    caption: String? = null,
    enabled: Boolean = true,
) {
    SettingRowWithIcons(
        label = label,
        value = if (checked) stringResource(R.string.option_on) else stringResource(R.string.option_off),
        caption = caption,
        currentValue = checked,
        options = listOf(false, true),
        onOptionSelected = onCheckedChange,
        optionDescription = { if (it) stringResource(R.string.toggle_on, label) else stringResource(R.string.toggle_off, label) },
        enabled = enabled,
        iconProvider = { on, tint, _ -> OptionIcon(if (on) onIcon else offIcon, tint) },
    )
}

/** "Mic level": the value as in the other rows, with a reset next to it and the slider below. */
@Composable
private fun MicLevelRow(db: Int, applies: Boolean, onChange: (Int) -> Unit) {
    // Follows the thumb; stored when it is let go.
    var shown by remember(db) { mutableIntStateOf(db) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(stringResource(R.string.mic_level), style = MaterialTheme.typography.bodyMedium, color = Color.White)
                Text(
                    decibelText(shown).text(),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (applies) 1f else 0.4f),
                )
                val caption = if (applies) micLevelHint(shown) else stringResource(R.string.mic_level_not_on_lens)
                caption?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.6f))
                }
            }
            if (applies && shown != MicLevel.DEFAULT_DB) {
                TextButton(onClick = {
                    shown = MicLevel.DEFAULT_DB
                    onChange(MicLevel.DEFAULT_DB)
                }) { Text(stringResource(R.string.reset)) }
            }
        }
        MicLevelSlider(shown, onMove = { shown = it }, onDone = { onChange(shown) }, enabled = applies)
    }
}

@Composable
private fun OptionButton(
    selected: Boolean,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable (Color, Color) -> Unit,
) {
    val corner by animateDpAsState(if (selected) OptionSize / 2 else 12.dp, tween(200), label = "optionCorner")
    val container by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        tween(200), label = "optionBg"
    )
    val tint by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
        tween(200), label = "optionFg"
    )
    Box(
        modifier = Modifier
            .size(OptionSize)
            .clip(RoundedCornerShape(corner))
            .background(container)
            .semantics {
                contentDescription = description
                role = Role.RadioButton
                this.selected = selected
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content(tint, container)
    }
}

@Composable
private fun OptionIcon(icon: ImageVector, tint: Color) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
}

/** Outlined frame with the photo's shape (4:3 / 16:9 in portrait, or square). */
@Composable
private fun RatioGlyph(width: Dp, height: Dp, tint: Color) {
    Box(Modifier.size(width, height).border(2.dp, tint, RoundedCornerShape(3.dp)))
}

@Preview(widthDp = 412, heightDp = 620, showBackground = true, backgroundColor = 0xFF3A3A3A)
@Composable
private fun PhotoSettingsSheetPreview() {
    ViewfinderTheme {
        Surface(color = SheetColor, contentColor = Color.White) {
            val prefs = UserPreferences(timer = TimerMode.SEC_3, lightMode = LightMode.AUTO_NIGHT_SIGHT)
            SettingsSheetContent(
                prefs, ModeCapabilities.forMode(CameraMode.PHOTO, isFrontCamera = false, prefs),
                {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}
            )
        }
    }
}

@Preview(widthDp = 412, heightDp = 620, showBackground = true, backgroundColor = 0xFF3A3A3A)
@Composable
private fun MoreSettingsPreview() {
    ViewfinderTheme {
        Surface(color = SheetColor, contentColor = Color.White) {
            val prefs = UserPreferences(hdrPhoto = true, lightMode = LightMode.FLASH, gridMode = GridMode.GRID_3X3)
            Box(Modifier.padding(16.dp)) {
                MoreSettings(
                    prefs, ModeCapabilities.forMode(CameraMode.PHOTO, isFrontCamera = false, prefs),
                    {}, {}, {}, {}, {}, {}, {},
                )
            }
        }
    }
}

@Preview(widthDp = 412, heightDp = 520, showBackground = true, backgroundColor = 0xFF3A3A3A)
@Composable
private fun SlowMotionSettingsSheetPreview() {
    ViewfinderTheme {
        Surface(color = SheetColor, contentColor = Color.White) {
            val prefs = UserPreferences()
            SettingsSheetContent(
                prefs, ModeCapabilities.forMode(CameraMode.SLOW_MO, isFrontCamera = false, prefs),
                {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}
            )
        }
    }
}

@Preview(widthDp = 412, heightDp = 520, showBackground = true, backgroundColor = 0xFF3A3A3A)
@Composable
private fun VideoSettingsSheetPreview() {
    ViewfinderTheme {
        Surface(color = SheetColor, contentColor = Color.White) {
            val prefs = UserPreferences()
            SettingsSheetContent(
                prefs, ModeCapabilities.forMode(CameraMode.VIDEO, isFrontCamera = false, prefs),
                {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}
            )
        }
    }
}
