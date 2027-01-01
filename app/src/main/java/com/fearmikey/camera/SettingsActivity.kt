package com.fearmikey.camera

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.fearmikey.camera.data.engine.ExternalMics
import com.fearmikey.camera.data.engine.FocusLightSupport
import com.fearmikey.camera.data.engine.FrameRateSupport
import com.fearmikey.camera.data.engine.PhotoColorSupport
import com.fearmikey.camera.data.engine.processing.ZoomEnhancer
import com.fearmikey.camera.data.engine.stabilizer.AppStabilizerCheck
import com.fearmikey.camera.data.engine.stabilizer.CalibrationOffer
import com.fearmikey.camera.data.engine.stabilizer.GyroDelays
import com.fearmikey.camera.data.repository.UserPreferencesRepository
import com.fearmikey.camera.data.repository.SdCards
import com.fearmikey.camera.domain.model.AppIcon
import com.fearmikey.camera.domain.model.FeatureLevel
import com.fearmikey.camera.domain.model.FeatureSupport
import com.fearmikey.camera.domain.model.FocusLightMode
import com.fearmikey.camera.domain.model.GridMode
import com.fearmikey.camera.domain.model.ImageSaveMode
import com.fearmikey.camera.domain.model.ConnectedMics
import com.fearmikey.camera.domain.model.MicChoice
import com.fearmikey.camera.domain.model.MicLevel
import com.fearmikey.camera.domain.model.MicPolicy
import com.fearmikey.camera.domain.model.ResolutionMode
import com.fearmikey.camera.domain.model.CardProblem
import com.fearmikey.camera.domain.model.SaveFolder
import com.fearmikey.camera.domain.model.SaveStorage
import com.fearmikey.camera.domain.model.SaveTarget
import com.fearmikey.camera.domain.model.SdCard
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.AudioCodec
import com.fearmikey.camera.domain.model.VideoCodec
import com.fearmikey.camera.data.engine.VideoEncoders
import com.fearmikey.camera.data.engine.opusEncoderAvailable
import com.fearmikey.camera.domain.model.VideoFrameRate
import com.fearmikey.camera.domain.model.VideoStreamPolicy
import com.fearmikey.camera.domain.model.VideoStabilization
import com.fearmikey.camera.domain.model.VideoResolution
import com.fearmikey.camera.domain.model.VolumeKeyAction
import com.fearmikey.camera.domain.model.ZoomEnhance
import com.fearmikey.camera.domain.model.ZoomEnhanceDenoise
import com.fearmikey.camera.domain.model.ZoomEnhanceDetail
import com.fearmikey.camera.ui.settings.MicLevelSlider
import com.fearmikey.camera.ui.settings.AppIconDialog
import com.fearmikey.camera.ui.settings.AppIconImage
import com.fearmikey.camera.ui.settings.saveFoldersSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.fearmikey.camera.ui.theme.CameraAppTheme

/** A permission refusal that comes back faster than this was Android's own (no dialog shown). */
private const val INSTANT_DENIAL_MS = 400L

/** External links shown in Settings → About / Support. Opened in the user's browser; the app itself has no network access. */
object AppLinks {
    const val SOURCE_CODE = "https://github.com/fearmikey/Aspicio-Camera"
    const val ISSUES = "$SOURCE_CODE/issues"
    const val CHANGELOG = "$SOURCE_CODE/blob/master/CHANGELOG.md"
    const val LICENSE = "$SOURCE_CODE/blob/master/LICENSE"
    const val APACHE_LICENSE = "https://www.apache.org/licenses/LICENSE-2.0"
    const val DONATE = "https://buymeacoffee.com/ximw7nxi1j"
}

/** On/off settings in [SettingsList]; [SettingsActions.onToggle] maps each to its repository update. */
enum class SettingToggle {
    LOCATION, LEVELER, CAMERA_SOUNDS, MIRROR_SELFIES, TIMER_LIGHT, UNDERWATER, PALM_TIMER,
    SCAN_CODES, DOUBLE_TAP, LOW_LIGHT, HDR, ULTRA_HDR, RICH_COLOR, MOTION_PHOTO, MOTION_PHOTO_SOUND, PORTRAIT_ORIGINAL,
    PORTRAIT_DEPTH, AUDIO, HDR_VIDEO, OPTIMIZE_FPS, AUDIO_ZOOM, ZOOM_ENHANCE, WHATS_NEW,
    NIGHT_TEST_DATA,
}

/** Dialogs in [SettingsList]: choice dialogs plus the About section's license dialogs. */
private enum class SettingsDialog {
    GRID, VOLUME, PHOTO_RESOLUTION, FILE_FORMAT, VIDEO_RESOLUTION, FRAME_RATE, STABILIZATION, ZOOM_DETAIL, ZOOM_DENOISE,
    APP_ICON, LICENSE, OPEN_SOURCE_LICENSES,
    VIDEO_CODEC, AUDIO_CODEC, MICROPHONE, SAVE_STORAGE, FOCUS_LIGHT,
}

/** Runtime dependencies shown in the "Open-source licenses" dialog (keep in sync with README.md). */
private val ThirdPartyLicenses = listOf(
    "AndroidX (Compose, CameraX, DataStore, Lifecycle, Media3)" to "Apache License 2.0",
    "Guava, Dagger (used by CameraX)" to "Apache License 2.0",
    "OpenCV 4.12" to "Apache License 2.0",
    "ZXing 3.6" to "Apache License 2.0",
    "Kotlin standard library & coroutines" to "Apache License 2.0",
)

/** Every action the settings list can trigger; keeps the list composable previewable. */
data class SettingsActions(
    val onToggle: (SettingToggle, Boolean) -> Unit = { _, _ -> },
    /** The folders for new photos and videos (SaveFolderActivity). */
    val onOpenSaveFolder: () -> Unit = {},
    val onSaveStorage: (SaveStorage) -> Unit = {},
    val onGridMode: (GridMode) -> Unit = {},
    val onVolumeKeyAction: (VolumeKeyAction) -> Unit = {},
    val onPhotoResolution: (ResolutionMode) -> Unit = {},
    val onSaveMode: (ImageSaveMode) -> Unit = {},
    val onFocusLight: (FocusLightMode) -> Unit = {},
    val onVideoResolution: (VideoResolution) -> Unit = {},
    val onVideoFrameRate: (VideoFrameRate) -> Unit = {},
    val onVideoStabilization: (VideoStabilization) -> Unit = {},
    val onVideoCodec: (VideoCodec) -> Unit = {},
    val onAudioCodec: (AudioCodec) -> Unit = {},
    val onMicrophone: (MicChoice) -> Unit = {},
    val onMicLevel: (Int) -> Unit = {},
    val onZoomEnhanceDetail: (ZoomEnhanceDetail) -> Unit = {},
    val onZoomEnhanceDenoise: (ZoomEnhanceDenoise) -> Unit = {},
    /** Picks the launcher icon; applied when the app is left (LauncherIconSwitcher). */
    val onAppIcon: (AppIcon) -> Unit = {},
    val onOpenUrl: (String) -> Unit = {},
    /** Shows the first-launch setup again (permissions, power button, device check). */
    val onRunSetup: () -> Unit = {},
    /** This version's release notes (WhatsNewActivity, in the app). */
    val onOpenWhatsNew: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
class SettingsActivity : ComponentActivity() {
    /** Whether the "What's new" notification can show (WhatsNewNotifier.canPost); re-read on resume. */
    private var notificationsAllowed by mutableStateOf(true)
    private var notificationRequestedAt = 0L

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsAllowed = WhatsNewNotifier.canPost(this)
        // Refused at once, without a dialog: Android no longer asks, so open where it can be changed.
        if (!granted && SystemClock.elapsedRealtime() - notificationRequestedAt < INSTANT_DENIAL_MS) openNotificationSettings()
    }

    override fun onResume() {
        super.onResume()
        notificationsAllowed = WhatsNewNotifier.canPost(this)
        microphoneAllowed = hasMicrophone()
    }

    /**
     * Settings > Advanced > "What's new notifications" turned on: asks for POST_NOTIFICATIONS
     * (Android 13+) when it is missing, or opens the app's notification settings when the user
     * switched them off there. The only places the app asks are here and the setup.
     */
    private fun allowWhatsNewNotifications() {
        if (WhatsNewNotifier.canPost(this)) return
        val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            notificationRequestedAt = SystemClock.elapsedRealtime()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openNotificationSettings()
        }
    }

    /** Whether the microphone is allowed (motion photos' sound); re-read on resume. */
    private var microphoneAllowed by mutableStateOf(false)
    private var microphoneRequestedAt = 0L

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneAllowed = granted
        if (granted) {
            lifecycleScope.launch { UserPreferencesRepository(this@SettingsActivity).updateMotionPhotoSound(true) }
        } else if (SystemClock.elapsedRealtime() - microphoneRequestedAt < INSTANT_DENIAL_MS) {
            // Refused at once, without a dialog: Android no longer asks, so open where it can be changed.
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
            }
        }
    }

    /** True when the microphone is allowed already. Else asks for it; the switch turns on once it is granted. */
    private fun allowMicrophone(): Boolean {
        microphoneAllowed = hasMicrophone()
        if (!microphoneAllowed) {
            microphoneRequestedAt = SystemClock.elapsedRealtime()
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        return microphoneAllowed
    }

    private fun hasMicrophone() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openNotificationSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val repository = UserPreferencesRepository(this)
        val iconSwitcher = (application as CameraApp).iconSwitcher

        setContent {
            val prefs by repository.userPreferencesFlow.collectAsState(initial = UserPreferences())
            val scope = rememberCoroutineScope()
            // The enabled launcher alias, or the pick waiting for the app to be left (see AppIcon).
            var appIcon by remember { mutableStateOf(iconSwitcher.chosen()) }
            val actions = remember {
                SettingsActions(
                    onToggle = { key, value ->
                        scope.launch {
                            when (key) {
                                SettingToggle.LOCATION -> repository.updateLocationTagging(value)
                                SettingToggle.LEVELER -> repository.updateShowLeveler(value)
                                SettingToggle.CAMERA_SOUNDS -> repository.updateCameraSounds(value)
                                SettingToggle.MIRROR_SELFIES -> repository.updateMirrorSelfies(value)
                                SettingToggle.TIMER_LIGHT -> repository.updateTimerLight(value)
                                SettingToggle.UNDERWATER -> repository.updateUnderwater(value)
                                SettingToggle.PALM_TIMER -> repository.updateGestureTrigger(value)
                                SettingToggle.SCAN_CODES -> repository.updateScanQrCodes(value)
                                SettingToggle.DOUBLE_TAP -> repository.updateDoubleTapSwitch(value)
                                SettingToggle.LOW_LIGHT -> repository.updateLowLightSuggestion(value)
                                SettingToggle.HDR -> repository.updateHdrPhoto(value)
                                SettingToggle.ULTRA_HDR -> repository.updateUltraHdr(value)
                                SettingToggle.RICH_COLOR -> repository.updateRichColor(value)
                                SettingToggle.MOTION_PHOTO -> repository.updateMotionPhoto(value)
                                SettingToggle.MOTION_PHOTO_SOUND -> if (!value || allowMicrophone()) repository.updateMotionPhotoSound(value)
                                SettingToggle.PORTRAIT_ORIGINAL -> repository.updatePortraitKeepOriginal(value)
                                SettingToggle.PORTRAIT_DEPTH -> repository.updatePortraitSaveDepth(value)
                                SettingToggle.AUDIO -> repository.updateRecordAudio(value)
                                SettingToggle.HDR_VIDEO -> repository.updateHdrVideo(value)
                                SettingToggle.OPTIMIZE_FPS -> repository.updateOptimizeFps(value)
                                SettingToggle.AUDIO_ZOOM -> repository.updateAudioZoom(value)
                                SettingToggle.ZOOM_ENHANCE -> repository.updateZoomEnhance(value)
                                SettingToggle.WHATS_NEW -> {
                                    repository.updateWhatsNewNotifications(value)
                                    if (value) allowWhatsNewNotifications()
                                }
                                SettingToggle.NIGHT_TEST_DATA -> repository.updateNightTestData(value)
                            }
                        }
                    },
                    onOpenSaveFolder = { startActivity(Intent(this, SaveFolderActivity::class.java)) },
                    onSaveStorage = { scope.launch { repository.updateSaveStorage(it) } },
                    onGridMode = { scope.launch { repository.updateGridMode(it) } },
                    onVolumeKeyAction = { scope.launch { repository.updateVolumeKeyAction(it) } },
                    onPhotoResolution = { scope.launch { repository.updateResolution(it) } },
                    onSaveMode = { scope.launch { repository.updateSaveMode(it) } },
                    onFocusLight = { scope.launch { repository.updateFocusLight(it) } },
                    onVideoResolution = { scope.launch { repository.updateVideoResolution(it) } },
                    onVideoFrameRate = { scope.launch { repository.updateVideoFrameRate(it) } },
                    onVideoStabilization = { scope.launch { repository.updateVideoStabilization(it) } },
                    onVideoCodec = { scope.launch { repository.updateVideoCodec(it) } },
                    onAudioCodec = { scope.launch { repository.updateAudioCodec(it) } },
                    onMicrophone = { scope.launch { repository.updateMicrophone(it) } },
                    onMicLevel = { scope.launch { repository.updateMicLevel(it) } },
                    onZoomEnhanceDetail = { scope.launch { repository.updateZoomEnhanceDetail(it) } },
                    onZoomEnhanceDenoise = { scope.launch { repository.updateZoomEnhanceDenoise(it) } },
                    onAppIcon = { icon ->
                        iconSwitcher.request(icon)
                        appIcon = icon
                    },
                    onOpenUrl = ::openUrl,
                    // MainActivity, underneath, shows the setup as soon as the preference changes.
                    onRunSetup = {
                        scope.launch {
                            repository.resetOnboarding()
                            finish()
                        }
                    },
                    onOpenWhatsNew = { startActivity(Intent(this, WhatsNewActivity::class.java)) },
                )
            }

            CameraAppTheme {
                val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
                val barColor = MaterialTheme.colorScheme.surfaceContainer
                Scaffold(
                    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                    containerColor = barColor,
                    topBar = {
                        LargeTopAppBar(
                            title = { Text("Settings") },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                                }
                            },
                            colors = TopAppBarDefaults.largeTopAppBarColors(
                                containerColor = barColor,
                                scrolledContainerColor = barColor,
                            ),
                            scrollBehavior = scrollBehavior,
                        )
                    },
                ) { padding ->
                    SettingsList(
                        prefs = prefs, actions = actions, appIcon = appIcon, contentPadding = padding,
                        notificationsAllowed = notificationsAllowed, microphoneAllowed = microphoneAllowed,
                    )
                }
            }
        }
    }

    /** Opens [url] in the browser (the camera app itself never touches the network). */
    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app found to open $url", Toast.LENGTH_LONG).show()
        }
    }
}

/** The SD card in the phone, kept up to date while it is put in or taken out. */
@Composable
private fun rememberSdCard(): SdCard? {
    val context = LocalContext.current
    var card by remember { mutableStateOf(SdCards.current(context)) }
    DisposableEffect(context) {
        val storage = context.getSystemService(StorageManager::class.java)
        val callback = object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) {
                card = SdCards.current(context)
            }
        }
        runCatching { storage?.registerStorageVolumeCallback(context.mainExecutor, callback) }
        onDispose { runCatching { storage?.unregisterStorageVolumeCallback(callback) } }
    }
    return card
}

private fun storageText(freeSpace: String, folder: SaveFolder, target: SaveTarget): String = when {
    target.card != null -> "$freeSpace on the phone · Saved to ${folder.relativePath} on the SD card"
    target.problem == CardProblem.MISSING -> "$freeSpace · No SD card: saved to ${folder.relativePath} on the phone"
    target.problem == CardProblem.FULL -> "$freeSpace · The SD card is full: saved to ${folder.relativePath} on the phone"
    target.problem != null -> "$freeSpace · The SD card is read-only: saved to ${folder.relativePath} on the phone"
    else -> "$freeSpace · Saved to ${folder.relativePath}"
}

@Composable
fun SettingsList(
    prefs: UserPreferences,
    actions: SettingsActions,
    modifier: Modifier = Modifier,
    appIcon: AppIcon = AppIcon.DEFAULT,
    contentPadding: PaddingValues = PaddingValues(),
    /** Android lets the app post notifications (WhatsNewNotifier.canPost). */
    notificationsAllowed: Boolean = true,
    /** The microphone is allowed (motion photos' sound). */
    microphoneAllowed: Boolean = true,
) {
    val context = LocalContext.current
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }
    val freeSpace = remember {
        runCatching {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            Formatter.formatShortFileSize(context, stat.availableBytes) + " available"
        }.getOrDefault("Unknown")
    }
    val sdCard = rememberSdCard()
    // Where the next photo goes, and why it isn't the chosen card.
    val saveTarget = SaveTarget.choose(prefs.saveFolders.storage, sdCard)

    // Zoom Enhance's Auto detail level on this phone (memory, cores, media performance class).
    val autoDetail = remember { ZoomEnhance.autoDetail(ZoomEnhancer.deviceSpecs(context)) }
    // Off where the setup's device check found that the phone cannot run it (DeviceCheck).
    val zoomEnhanceOffered = prefs.zoomEnhanceSupport != FeatureSupport.UNAVAILABLE
    // Ultra HDR / Rich color: what the back camera offers (Camera2 characteristics).
    val photoColor = remember { PhotoColorSupport.query(context) }
    val focusLightOffered = remember { FocusLightSupport.onThisPhone(context) }
    val fps60Resolutions = remember { FrameRateSupport.ofAnyCamera(context) }
    val videoSizes = remember { com.fearmikey.camera.data.engine.VideoResolutionSupport.ofPhone(context) }
    val videoResolution = VideoStreamPolicy.recordedResolution(videoSizes.any, prefs.videoResolution)
    val frontRecords = VideoStreamPolicy.recordedResolution(videoSizes.front, videoResolution)
    val offers60 = VideoStreamPolicy.offers60(fps60Resolutions, videoResolution)
    val shownRate = VideoStreamPolicy.shownFrameRate(prefs.videoFrameRate, offers60)

    val close = { dialog = null }
    when (dialog) {
        SettingsDialog.GRID -> ChoiceDialog("Grid", GridMode.entries, prefs.gridMode, { it.label }, { actions.onGridMode(it); close() }, close)
        SettingsDialog.VOLUME -> ChoiceDialog("Volume key action", VolumeKeyAction.entries, prefs.volumeKeyAction, { it.label }, { actions.onVolumeKeyAction(it); close() }, close)
        SettingsDialog.PHOTO_RESOLUTION -> ChoiceDialog("Photo resolution", ResolutionMode.entries, prefs.resolution, { it.label }, { actions.onPhotoResolution(it); close() }, close)
        SettingsDialog.FILE_FORMAT -> ChoiceDialog("File format", ImageSaveMode.entries, prefs.saveMode, { it.label }, { actions.onSaveMode(it); close() }, close)
        SettingsDialog.FOCUS_LIGHT -> ChoiceDialog("Focus light", FocusLightMode.entries, prefs.focusLight, { it.label }, { actions.onFocusLight(it); close() }, close, description = { it.description })
        SettingsDialog.VIDEO_RESOLUTION -> ChoiceDialog("Video resolution", VideoResolution.entries.filter { videoSizes.any == null || it in videoSizes.any }, videoResolution, { it.value }, { actions.onVideoResolution(it); close() }, close)
        SettingsDialog.FRAME_RATE -> ChoiceDialog("Frame rate", VideoStreamPolicy.frameRates(offers60), shownRate, { it.label }, { actions.onVideoFrameRate(it); close() }, close)
        SettingsDialog.STABILIZATION -> ChoiceDialog("Stabilization", VideoStabilization.entries, prefs.videoStabilization, { it.label }, { actions.onVideoStabilization(it); close() }, close, description = { it.description })
        SettingsDialog.ZOOM_DETAIL -> ChoiceDialog("Zoom Enhance detail", ZoomEnhanceDetail.entries, prefs.zoomEnhanceDetail, { zoomDetailDescription(it, autoDetail) }, { actions.onZoomEnhanceDetail(it); close() }, close)
        SettingsDialog.ZOOM_DENOISE -> ChoiceDialog("Zoom Enhance noise reduction", ZoomEnhanceDenoise.entries, prefs.zoomEnhanceDenoise, ::zoomDenoiseDescription, { actions.onZoomEnhanceDenoise(it); close() }, close)
        SettingsDialog.APP_ICON -> AppIconDialog(current = appIcon, onSelect = actions.onAppIcon, onDismiss = close)
        SettingsDialog.LICENSE -> LicenseDialog(onViewFull = { actions.onOpenUrl(AppLinks.LICENSE); close() }, onDismiss = close)
        SettingsDialog.OPEN_SOURCE_LICENSES -> OpenSourceLicensesDialog(onViewApache = { actions.onOpenUrl(AppLinks.APACHE_LICENSE); close() }, onDismiss = close)
        SettingsDialog.MICROPHONE -> ChoiceDialog("Microphone", MicChoice.entries, prefs.microphone, { it.label }, { actions.onMicrophone(it); close() }, close, description = { it.description })
        SettingsDialog.VIDEO_CODEC -> ChoiceDialog("Video format", remember { VideoEncoders.offered() }, prefs.videoCodec, { it.label }, { actions.onVideoCodec(it); close() }, close, description = { it.description })
        SettingsDialog.AUDIO_CODEC -> ChoiceDialog("Audio format", AudioCodec.entries, prefs.audioCodec, { it.label }, { actions.onAudioCodec(it); close() }, close, description = { it.description })
        SettingsDialog.SAVE_STORAGE -> ChoiceDialog("Save to", SaveStorage.entries, prefs.saveFolders.storage, { it.label }, { actions.onSaveStorage(it); close() }, close)
        null -> Unit
    }

    val versionName = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "—"
    }
    val toggle = actions.onToggle
    val layoutDirection = LocalLayoutDirection.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = contentPadding.calculateStartPadding(layoutDirection) + 16.dp,
            end = contentPadding.calculateEndPadding(layoutDirection) + 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 32.dp,
        ),
    ) {
        // Setting names match the in-camera quick-settings sheet (SettingsSheet.kt).
        item {
            SettingsGroup("General") {
                SettingsItem(Icons.Outlined.LocationOn, "Save location", "Add GPS coordinates to photos and videos. Other apps may be able to view this information.", prefs.locationTagging, onCheckedChange = { toggle(SettingToggle.LOCATION, it) })
                SettingsItem(Icons.Outlined.MusicNote, "Camera sounds", "Shutter, timer and recording sounds", prefs.cameraSounds, onCheckedChange = { toggle(SettingToggle.CAMERA_SOUNDS, it) })
                SettingsItem(Icons.Outlined.SdStorage, "Device storage", storageText(freeSpace, prefs.saveFolders.main, saveTarget))
                // Only with a card in the phone. Without it the row above says where files go.
                if (sdCard != null) {
                    val free = Formatter.formatShortFileSize(context, sdCard.freeBytes)
                    SettingsItem(
                        Icons.Outlined.SdCard, "Save to",
                        "${prefs.saveFolders.storage.label} · $free free on the SD card. If the card is missing, full or can't be written to, photos and videos go to the phone.",
                        onClick = { dialog = SettingsDialog.SAVE_STORAGE },
                    )
                }
                SettingsItem(Icons.Outlined.Folder, "Save folder", saveFoldersSummary(prefs.saveFolders), onClick = actions.onOpenSaveFolder)
                SettingsItem(Icons.Outlined.QrCodeScanner, "Scan QR codes & barcodes", "Outline codes in view and suggest an action (Photo mode). Also scan from an image. Decoded on-device.", prefs.scanQrCodes, onCheckedChange = { toggle(SettingToggle.SCAN_CODES, it) })
            }
        }
        item {
            SettingsGroup("Composition") {
                SettingsItem(Icons.Outlined.Straighten, "Framing hints", "Level in landscape and when shooting straight down", prefs.showLeveler, onCheckedChange = { toggle(SettingToggle.LEVELER, it) })
                SettingsItem(Icons.Outlined.GridOn, "Grid", prefs.gridMode.label, onClick = { dialog = SettingsDialog.GRID })
                SettingsItem(Icons.Outlined.Flip, "Keep selfies as seen", "Save selfies and front-camera videos mirrored, as they appear on screen", prefs.mirrorSelfies, onCheckedChange = { toggle(SettingToggle.MIRROR_SELFIES, it) })
            }
        }
        item {
            SettingsGroup("Fast access") {
                SettingsItem(Icons.AutoMirrored.Outlined.VolumeUp, "Volume key action", prefs.volumeKeyAction.label, onClick = { dialog = SettingsDialog.VOLUME })
                SettingsItem(Icons.Outlined.Cameraswitch, "Double-tap to switch camera", "Double-tap the viewfinder to flip between front and back", prefs.doubleTapSwitch, onCheckedChange = { toggle(SettingToggle.DOUBLE_TAP, it) })
                SettingsItem(Icons.Outlined.PanTool, "Palm timer", "Hold up an open hand, palm toward the camera, for half a second to start a 3-second timer", prefs.gestureTrigger, onCheckedChange = { toggle(SettingToggle.PALM_TIMER, it) })
            }
        }
        item {
            SettingsGroup("Photo") {
                SettingsItem(Icons.Outlined.HdrOn, "HDR", if (prefs.limits.hdr == FeatureLevel.OFF) "Not available: merging HDR photos needs more memory than this phone has." else "Capture an exposure bracket and merge it for more detail in highlights and shadows (slower). Rear camera, not with the flash or RAW + JPEG." + (if (prefs.limits.hdr == FeatureLevel.LIGHT) " On this phone HDR photos are about 4 MP, to save memory." else ""), prefs.hdrPhotoActive, enabled = prefs.limits.hdr != FeatureLevel.OFF, onCheckedChange = { toggle(SettingToggle.HDR, it) })
                SettingsItem(Icons.Outlined.PhotoSizeSelectLarge, "Resolution", "${prefs.resolution.label} · rear camera, Photo mode", onClick = { dialog = SettingsDialog.PHOTO_RESOLUTION })
                SettingsItem(Icons.Outlined.Photo, "File format", "${prefs.saveMode.label} · rear camera, Photo mode", onClick = { dialog = SettingsDialog.FILE_FORMAT })
                SettingsItem(Icons.Outlined.HdrAuto, "Ultra HDR", if (photoColor.ultraHdr) "Save Photo mode pictures with a gain map, so HDR screens show brighter highlights; other screens show the normal photo. HDR, Night, Portrait and RAW photos stay standard." else "Not available: this camera doesn't offer Ultra HDR photos (needs Android 14 or newer).", prefs.ultraHdr && photoColor.ultraHdr, enabled = photoColor.ultraHdr, onCheckedChange = { toggle(SettingToggle.ULTRA_HDR, it) })
                SettingsItem(Icons.Outlined.ColorLens, "Rich color", if (photoColor.richColor) "Save HDR, Night, Long exposure and RAW + JPEG photos in Display P3 for more vivid colors on wide-color screens. Regular photos stay sRGB." else "Not available: this camera doesn't offer Display P3 photos (needs Android 14 or newer).", prefs.richColor && photoColor.richColor, enabled = photoColor.richColor, onCheckedChange = { toggle(SettingToggle.RICH_COLOR, it) })
                SettingsItem(Icons.Outlined.MotionPhotosOn, "Motion photo", "Photo mode pictures also carry a clip of about 3 seconds from around the shutter, which gallery apps like Google Photos can play. Each file gets a few MB bigger, and the camera uses more battery. HDR, RAW + JPEG, Night, burst and Zoom Enhance photos are saved without a clip.", prefs.motionPhoto, onCheckedChange = { toggle(SettingToggle.MOTION_PHOTO, it) })
                SettingsItem(Icons.Outlined.Mic, "Record sound", "For motion photos. The microphone then runs the whole time Photo mode is open.", prefs.motionPhoto && prefs.motionPhotoSound && microphoneAllowed, enabled = prefs.motionPhoto, onCheckedChange = { toggle(SettingToggle.MOTION_PHOTO_SOUND, it) })
                SettingsItem(Icons.Outlined.NightsStay, "Low-light suggestions", "Offer Night mode when the scene is dark", prefs.lowLightSuggestion, onCheckedChange = { toggle(SettingToggle.LOW_LIGHT, it) })
                // Only on phones that can: a rear camera with a light and autofocus.
                if (focusLightOffered) SettingsItem(Icons.Outlined.CenterFocusStrong, "Focus light", "${prefs.focusLight.label}. In the dark, the rear light helps when you tap or long-press to focus, and goes off before the photo. Photo and Portrait.", onClick = { dialog = SettingsDialog.FOCUS_LIGHT })
                SettingsItem(Icons.Outlined.Portrait, "Keep original portraits", "Also save Portrait photos without the background blur", prefs.portraitKeepOriginal, onCheckedChange = { toggle(SettingToggle.PORTRAIT_ORIGINAL, it) })
                SettingsItem(Icons.Outlined.Layers, "Editable blur", if (prefs.limits.portraitDepth == FeatureLevel.OFF) "Not available: measuring depth needs more memory than this phone has. Portrait blurs the background evenly." else "Portrait photos also carry the photo without blur and a depth map, so the blur can be changed or removed later, for example in Google Photos (Edit > Tools > Blur). Portrait files get about twice as big.", prefs.portraitSaveDepthActive, enabled = prefs.limits.portraitDepth != FeatureLevel.OFF, onCheckedChange = { toggle(SettingToggle.PORTRAIT_DEPTH, it) })
                SettingsItem(Icons.Outlined.AutoAwesome, "Zoom Enhance", if (zoomEnhanceOffered) "Also save an AI-upscaled copy of photos zoomed in far past a lens, where the camera only stretches a small crop of the sensor (e.g. 4x and up on the main camera). Made on the phone in the background; takes several seconds. 12 MP photos, rear camera." else "Not offered: this phone did not pass the setup's test of AI upscaling (Advanced > Run setup again tests it once more).", prefs.zoomEnhanceActive, enabled = zoomEnhanceOffered, onCheckedChange = { toggle(SettingToggle.ZOOM_ENHANCE, it) })
                SettingsItem(Icons.Outlined.Tune, "Zoom Enhance detail", zoomDetailDescription(prefs.zoomEnhanceDetail, autoDetail), enabled = prefs.zoomEnhanceActive, onClick = { dialog = SettingsDialog.ZOOM_DETAIL })
                SettingsItem(Icons.Outlined.Grain, "Zoom Enhance noise reduction", zoomDenoiseDescription(prefs.zoomEnhanceDenoise), enabled = prefs.zoomEnhanceActive, onClick = { dialog = SettingsDialog.ZOOM_DENOISE })
            }
        }
        item {
            SettingsGroup("Video") {
                SettingsItem(Icons.Outlined.HighQuality, "Resolution", if (frontRecords == videoResolution) videoResolution.value else "${videoResolution.value}. The front camera records ${frontRecords.value}.", onClick = { dialog = SettingsDialog.VIDEO_RESOLUTION })
                SettingsItem(Icons.Outlined.Speed, "Frame rate", if (offers60) shownRate.label else "${shownRate.label}. 60 fps isn't offered at ${videoResolution.value} by this phone's cameras.", onClick = { dialog = SettingsDialog.FRAME_RATE })
                SettingsItem(Icons.Outlined.Vibration, "Stabilization", prefs.videoStabilization.label, onClick = { dialog = SettingsDialog.STABILIZATION })
                CalibrationRow()
                // Debuggable builds only, once a video was recorded.
                val clipData = remember(prefs.videoStabilization) { AppStabilizerShare.files(context) }
                if (clipData.isNotEmpty()) {
                    SettingsItem(Icons.Outlined.BugReport, "Share stabilization test data", "How the phone moved and what its camera reported in the last ${clipData.size} videos and calibrations. No location, picture or sound.", onClick = { AppStabilizerShare.share(context) })
                }
                SettingsItem(Icons.Outlined.HdrAuto, "HDR video", "Record 10-bit HDR (HLG, saved as H.265) in Video mode when the camera supports it, for brighter highlights on HDR screens. Not in slow motion or time lapse.", prefs.hdrVideo, onCheckedChange = { toggle(SettingToggle.HDR_VIDEO, it) })
                SettingsItem(Icons.Outlined.VideoFile, "Video format", prefs.videoCodec.label, onClick = { dialog = SettingsDialog.VIDEO_CODEC })
                SettingsItem(Icons.Outlined.Mic, "Record audio", null, prefs.recordAudio, onCheckedChange = { toggle(SettingToggle.AUDIO, it) })
                if (prefs.recordAudio && opusEncoderAvailable) SettingsItem(Icons.Outlined.AudioFile, "Audio format", prefs.audioCodec.label, onClick = { dialog = SettingsDialog.AUDIO_CODEC })
                if (prefs.recordAudio) SettingsItem(Icons.Outlined.MicExternalOn, "Microphone", MicPolicy.status(prefs.microphone, rememberConnectedMics()), onClick = { dialog = SettingsDialog.MICROPHONE })
                if (prefs.recordAudio) MicLevelItem(prefs.micLevelDb, actions.onMicLevel)
                SettingsItem(Icons.Outlined.SettingsVoice, "Audio zoom", "Focus the microphones on what you zoom into, on phones that support it. For now only on extra lenses that are separate cameras; regular Video mode can't steer the microphones yet.", prefs.audioZoom, enabled = prefs.recordAudio, onCheckedChange = { toggle(SettingToggle.AUDIO_ZOOM, it) })
                SettingsItem(Icons.Outlined.Brightness4, "Optimize FPS", "At 60 fps, switch to 30 fps in low light for brighter, cleaner video, and back to 60 when there is light again (Video mode).", prefs.optimizeFps, onCheckedChange = { toggle(SettingToggle.OPTIMIZE_FPS, it) })
            }
        }
        item {
            SettingsGroup("Appearance") {
                SettingsItem(Icons.Outlined.Palette, "App icon", appIcon.label, onClick = { dialog = SettingsDialog.APP_ICON })
            }
        }
        item {
            SettingsGroup("Advanced") {
                SettingsItem(Icons.Outlined.FlashlightOn, "Timer light", "Flash the rear light during the timer countdown", prefs.timerLight, onCheckedChange = { toggle(SettingToggle.TIMER_LIGHT, it) })
                SettingsItem(Icons.Outlined.ScubaDiving, "Underwater", "Restore the reds and greens water takes out, in the viewfinder, photos and video. For a phone in a waterproof case or housing. On cameras that can't adjust their own colors, photos are corrected after saving and the viewfinder shows an approximation; video stays as shot there.", prefs.underwater, onCheckedChange = { toggle(SettingToggle.UNDERWATER, it) })
                SettingsItem(
                    Icons.Outlined.Notifications, "What's new notifications",
                    if (prefs.whatsNewNotifications && !notificationsAllowed) {
                        "Notifications are off for this app in Android. Turn this on to allow them."
                    } else {
                        "After an update, one quiet notification lists what changed. No sound, no popup."
                    },
                    prefs.whatsNewNotifications && notificationsAllowed,
                    onCheckedChange = { toggle(SettingToggle.WHATS_NEW, it) },
                )
                SettingsItem(Icons.Outlined.RestartAlt, "Run setup again", "Permissions, the power button shortcut and the test of what this phone can do", onClick = actions.onRunSetup)
                if (BuildConfig.DEBUG) {
                    SettingsItem(Icons.Outlined.BugReport, "Save Night test data", "Test builds only. Each Night shot also saves its frames, camera data and the photo as a zip (up to about 80 MB) in Download/Aspicio. After the photo it takes about 12 test pictures with other focus and noise settings: keep the phone still until \"Processing\" shows. No location.", prefs.nightTestData, onCheckedChange = { toggle(SettingToggle.NIGHT_TEST_DATA, it) })
                }
            }
        }

        item { SupportCard(onClick = { actions.onOpenUrl(AppLinks.DONATE) }) }
        item { AppInfoCard(versionName, appIcon) }
        item {
            SettingsGroup("About") {
                SettingsItem(Icons.Outlined.Code, "Source code", "github.com/fearmikey/Aspicio-Camera", external = true, onClick = { actions.onOpenUrl(AppLinks.SOURCE_CODE) })
                SettingsItem(Icons.Outlined.NewReleases, "What's new", "What changed in version $versionName", onClick = actions.onOpenWhatsNew)
                SettingsItem(Icons.Outlined.BugReport, "Report an issue", "Bugs and feature requests on GitHub", external = true, onClick = { actions.onOpenUrl(AppLinks.ISSUES) })
                SettingsItem(Icons.Outlined.Gavel, "License", "GNU General Public License v3.0 or later", onClick = { dialog = SettingsDialog.LICENSE })
                SettingsItem(Icons.Outlined.Description, "Open-source licenses", "OpenCV, AndroidX and Kotlin (Apache-2.0)", onClick = { dialog = SettingsDialog.OPEN_SOURCE_LICENSES })
            }
        }
    }
}

/**
 * The guided calibration, on phones where it can make a difference (CalibrationOffer): a one-time action, not a choice
 * of stabilization. Asks for the speed check if it hasn't run yet; the row appears once the phone passed.
 */
@Composable
private fun CalibrationRow() {
    val context = LocalContext.current
    if (LocalInspectionMode.current) return
    val speed by AppStabilizerCheck.speed.collectAsState()
    val changes by GyroDelays.changes.collectAsState()
    val offered by produceState(false, changes) {
        value = withContext(Dispatchers.IO) { CalibrationOffer.possible(context) && CalibrationOffer.useful(context) }
        if (value) AppStabilizerCheck.request(context, delayMs = 500)
    }
    if (!offered || !CalibrationOffer.fastEnough(context, speed)) return
    val done = remember(changes) { CalibrationOffer.done(context) }
    SettingsItem(
        Icons.Outlined.ScreenRotationAlt, "Calibrate stabilization",
        done?.let { "$it. Tap to measure again." } ?: "Once, about 15 seconds: helps Standard keep videos steadier when you pan or zoom in far",
        onClick = { StabilizerCalibrationActivity.open(context) },
    )
}

/** A Zoom Enhance detail level for its setting row and dialog; Auto names the level it picks here. */
private fun zoomDetailDescription(detail: ZoomEnhanceDetail, autoDetail: ZoomEnhanceDetail): String = when (detail) {
    ZoomEnhanceDetail.AUTO -> "Auto (${autoDetail.label} on this phone)"
    ZoomEnhanceDetail.FAST -> "Fast"
    ZoomEnhanceDetail.BALANCED -> "Balanced"
    ZoomEnhanceDetail.MAX -> "Max detail (slowest)"
}

private fun zoomDenoiseDescription(denoise: ZoomEnhanceDenoise): String = when (denoise) {
    ZoomEnhanceDenoise.AUTO -> "Auto (more in low light)"
    ZoomEnhanceDenoise.LOW -> "Low (keeps grain and fine texture)"
    ZoomEnhanceDenoise.MEDIUM -> "Medium"
    ZoomEnhanceDenoise.HIGH -> "High (smoothest)"
}

/** A titled section: header text above a rounded card holding the rows. */
@Composable
fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsHeader(title)
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceBright,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(vertical = 4.dp), content = content)
        }
    }
}

@Composable
fun SettingsHeader(title: String) {
    Text(
        text = title,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp),
    )
}

/**
 * One settings row. With [checked] + [onCheckedChange] it is a switch (the whole row toggles);
 * with [onClick] it opens a dialog, or a link when [external] (shows an open-in-new icon).
 */
@Composable
fun SettingsItem(
    icon: ImageVector?,
    title: String,
    description: String? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    external: Boolean = false,
    onClick: (() -> Unit)? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
) {
    val alpha = if (enabled) 1f else 0.4f
    val rowModifier = when {
        checked != null && onCheckedChange != null -> Modifier.toggleable(
            value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange,
        )
        onClick != null -> Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        else -> Modifier
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(rowModifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = alpha),
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(16.dp))
        }
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            description?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 16.sp,
                )
            }
        }
        when {
            checked != null -> Switch(
                checked = checked,
                onCheckedChange = null, // the row handles toggling (one accessibility node)
                enabled = enabled,
                thumbContent = if (checked) {
                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
                } else null,
            )
            external -> Icon(
                Icons.AutoMirrored.Outlined.OpenInNew,
                contentDescription = "Opens in browser",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** The external microphones connected now; follows plugging in and out while shown. */
@Composable
private fun rememberConnectedMics(): ConnectedMics {
    if (LocalInspectionMode.current) return ConnectedMics()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val mics = remember { ExternalMics(context) }
    var connected by remember { mutableStateOf(mics.connected) }
    DisposableEffect(owner) {
        mics.onChange = { connected = mics.connected }
        owner.lifecycle.addObserver(mics)
        onDispose {
            owner.lifecycle.removeObserver(mics)
            mics.onStop(owner)
        }
    }
    return connected
}

/** "Mic level": a settings row with a slider under its text. */
@Composable
private fun MicLevelItem(db: Int, onChange: (Int) -> Unit) {
    // Follows the thumb; stored when it is let go.
    var shown by remember(db) { mutableIntStateOf(db) }
    Column(Modifier.fillMaxWidth().padding(end = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SettingsItem(
                    Icons.Outlined.GraphicEq, "Mic level: ${MicLevel.label(shown)}",
                    "How loud videos are recorded. Not on extra lenses that are separate cameras." +
                        (MicLevel.hint(shown)?.let { " $it" } ?: ""),
                )
            }
            if (shown != MicLevel.DEFAULT_DB) {
                TextButton(onClick = {
                    shown = MicLevel.DEFAULT_DB
                    onChange(MicLevel.DEFAULT_DB)
                }) { Text("Reset") }
            }
        }
        MicLevelSlider(shown, onMove = { shown = it }, onDone = { onChange(shown) }, modifier = Modifier.padding(start = 56.dp))
    }
}

/** App identity at the top of the About section: icon, name, version and the FOSS promise. */
@Composable
private fun AppInfoCard(versionName: String, appIcon: AppIcon) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp),
        ) {
            // The icon the launcher shows now (Appearance > App icon).
            AppIconImage(appIcon, size = 72.dp)
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Version $versionName",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Free & open source. No ads, no analytics, no network access. All processing happens on your device using OpenCV and the Android camera APIs.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Highlighted Buy Me a Coffee link, shown above the About section. */
@Composable
private fun SupportCard(onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsHeader("Support")
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.LocalCafe, contentDescription = null, modifier = Modifier.size(28.dp))
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Buy me a coffee", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Enjoying the app? A small tip keeps it free, ad-free and in active development.",
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 16.sp,
                    )
                }
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "Opens in browser", modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun LicenseDialog(onViewFull: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Gavel, contentDescription = null) },
        title = { Text("GNU GPL v3.0 or later") },
        text = {
            Text(
                text = "Copyright (C) 2026 the Aspicio Camera contributors.\n\n" +
                    "This program is free software: you can redistribute it and/or modify it under the terms of the " +
                    "GNU General Public License as published by the Free Software Foundation, either version 3 of the " +
                    "License, or (at your option) any later version.\n\n" +
                    "This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without " +
                    "even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU " +
                    "General Public License for more details.",
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(onClick = onViewFull) { Text("Full license") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun OpenSourceLicensesDialog(onViewApache: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Description, contentDescription = null) },
        title = { Text("Open-source licenses") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text("This app is built with these free software libraries:", style = MaterialTheme.typography.bodyMedium)
                ThirdPartyLicenses.forEach { (name, license) ->
                    Column(modifier = Modifier.padding(top = 12.dp)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onViewApache) { Text("Apache 2.0 text") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
fun <T> ChoiceDialog(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    /** Optional second line under each option's label. */
    description: ((T) -> String)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.selectableGroup()) {
                options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .selectable(selected = option == selected, role = Role.RadioButton) { onSelect(option) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = option == selected, onClick = null)
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Text(label(option), style = MaterialTheme.typography.bodyLarge)
                            description?.let {
                                Text(
                                    it(option),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Preview(name = "Light", widthDp = 393, heightDp = 2900, showBackground = true)
@Preview(name = "Dark", widthDp = 393, heightDp = 2900, showBackground = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SettingsListPreview() {
    CameraAppTheme {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            SettingsList(prefs = UserPreferences(), actions = SettingsActions())
        }
    }
}
