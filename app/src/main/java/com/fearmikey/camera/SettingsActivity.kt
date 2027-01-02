package com.fearmikey.camera

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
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
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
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
import com.fearmikey.camera.data.engine.stabilizer.ClipTrace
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
import com.fearmikey.camera.ui.settings.LanguageDialog
import com.fearmikey.camera.ui.settings.MicLevelSlider
import com.fearmikey.camera.ui.settings.AppIconDialog
import com.fearmikey.camera.ui.settings.AppIconImage
import com.fearmikey.camera.ui.settings.currentLanguageName
import com.fearmikey.camera.ui.settings.micLevelHint
import com.fearmikey.camera.ui.settings.saveFoldersSummary
import com.fearmikey.camera.ui.util.AppLanguage
import com.fearmikey.camera.ui.util.Decimal
import com.fearmikey.camera.ui.util.currentResources
import com.fearmikey.camera.ui.util.decibelText
import com.fearmikey.camera.ui.util.descriptionRes
import com.fearmikey.camera.ui.util.labelRes
import com.fearmikey.camera.ui.util.micStatusText
import com.fearmikey.camera.ui.util.numberLocale
import com.fearmikey.camera.ui.util.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
    const val TRANSLATE = "$SOURCE_CODE/blob/master/CONTRIBUTING.md#translations"
    const val LICENSE = "$SOURCE_CODE/blob/master/LICENSE"
    const val APACHE_LICENSE = "https://www.apache.org/licenses/LICENSE-2.0"
    const val DONATE = "https://buymeacoffee.com/ximw7nxi1j"
}

/** On/off settings in [SettingsList]; [SettingsActions.onToggle] maps each to its repository update. */
enum class SettingToggle {
    LOCATION, LEVELER, CAMERA_SOUNDS, MIRROR_SELFIES, TIMER_LIGHT, UNDERWATER, PALM_TIMER,
    SCAN_CODES, DOUBLE_TAP, LOW_LIGHT, HDR, ULTRA_HDR, RICH_COLOR, MOTION_PHOTO, MOTION_PHOTO_SOUND, PORTRAIT_ORIGINAL,
    PORTRAIT_DEPTH, HDR_VIDEO, OPTIMIZE_FPS, AUDIO_ZOOM, ZOOM_ENHANCE, WHATS_NEW,
    NIGHT_TEST_DATA,
}

/** Dialogs in [SettingsList]: choice dialogs plus the About section's license dialogs. */
private enum class SettingsDialog {
    LANGUAGE, GRID, VOLUME, PHOTO_RESOLUTION, FILE_FORMAT, VIDEO_RESOLUTION, FRAME_RATE, STABILIZATION, ZOOM_DETAIL, ZOOM_DENOISE,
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

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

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
                            title = { Text(stringResource(R.string.settings)) },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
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
            Toast.makeText(this, getString(R.string.no_app_to_open_url, url), Toast.LENGTH_LONG).show()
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

@Composable
private fun storageText(freeSpace: String, folder: SaveFolder, target: SaveTarget): String = when {
    target.card != null -> stringResource(R.string.storage_saved_on_card, freeSpace, folder.relativePath)
    target.problem == CardProblem.MISSING -> stringResource(R.string.storage_no_card, freeSpace, folder.relativePath)
    target.problem == CardProblem.FULL -> stringResource(R.string.storage_card_full, freeSpace, folder.relativePath)
    target.problem != null -> stringResource(R.string.storage_card_read_only, freeSpace, folder.relativePath)
    else -> stringResource(R.string.storage_saved, freeSpace, folder.relativePath)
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
            Formatter.formatShortFileSize(context, stat.availableBytes)
        }.getOrNull()
    }?.let { stringResource(R.string.storage_available, it) } ?: stringResource(R.string.storage_unknown)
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
        SettingsDialog.LANGUAGE -> LanguageDialog(onDismiss = close)
        SettingsDialog.GRID -> ChoiceDialog(stringResource(R.string.grid), GridMode.entries, prefs.gridMode, { stringResource(it.labelRes) }, { actions.onGridMode(it); close() }, close)
        SettingsDialog.VOLUME -> ChoiceDialog(stringResource(R.string.volume_key_action), VolumeKeyAction.entries, prefs.volumeKeyAction, { stringResource(it.labelRes) }, { actions.onVolumeKeyAction(it); close() }, close)
        SettingsDialog.PHOTO_RESOLUTION -> ChoiceDialog(stringResource(R.string.photo_resolution), ResolutionMode.entries, prefs.resolution, { stringResource(it.labelRes) }, { actions.onPhotoResolution(it); close() }, close)
        SettingsDialog.FILE_FORMAT -> ChoiceDialog(stringResource(R.string.file_format), ImageSaveMode.entries, prefs.saveMode, { stringResource(it.labelRes) }, { actions.onSaveMode(it); close() }, close)
        SettingsDialog.FOCUS_LIGHT -> ChoiceDialog(stringResource(R.string.focus_light), FocusLightMode.entries, prefs.focusLight, { stringResource(it.labelRes) }, { actions.onFocusLight(it); close() }, close, description = { stringResource(it.descriptionRes) })
        SettingsDialog.VIDEO_RESOLUTION -> ChoiceDialog(stringResource(R.string.video_resolution), VideoResolution.entries.filter { videoSizes.any == null || it in videoSizes.any }, videoResolution, { it.value }, { actions.onVideoResolution(it); close() }, close)
        SettingsDialog.FRAME_RATE -> ChoiceDialog(stringResource(R.string.frame_rate), VideoStreamPolicy.frameRates(offers60), shownRate, { stringResource(it.labelRes) }, { actions.onVideoFrameRate(it); close() }, close)
        SettingsDialog.STABILIZATION -> ChoiceDialog(stringResource(R.string.stabilization), VideoStabilization.entries, prefs.videoStabilization, { stringResource(it.labelRes) }, { actions.onVideoStabilization(it); close() }, close, description = { stringResource(it.descriptionRes) })
        SettingsDialog.ZOOM_DETAIL -> ChoiceDialog(stringResource(R.string.zoom_enhance_detail), ZoomEnhanceDetail.entries, prefs.zoomEnhanceDetail, { zoomDetailDescription(it, autoDetail) }, { actions.onZoomEnhanceDetail(it); close() }, close)
        SettingsDialog.ZOOM_DENOISE -> ChoiceDialog(stringResource(R.string.zoom_enhance_denoise), ZoomEnhanceDenoise.entries, prefs.zoomEnhanceDenoise, { zoomDenoiseDescription(it) }, { actions.onZoomEnhanceDenoise(it); close() }, close)
        SettingsDialog.APP_ICON -> AppIconDialog(current = appIcon, onSelect = actions.onAppIcon, onDismiss = close)
        SettingsDialog.LICENSE -> LicenseDialog(onViewFull = { actions.onOpenUrl(AppLinks.LICENSE); close() }, onDismiss = close)
        SettingsDialog.OPEN_SOURCE_LICENSES -> OpenSourceLicensesDialog(onViewApache = { actions.onOpenUrl(AppLinks.APACHE_LICENSE); close() }, onDismiss = close)
        SettingsDialog.MICROPHONE -> ChoiceDialog(stringResource(R.string.microphone), MicChoice.entries, prefs.microphone, { stringResource(it.labelRes) }, { actions.onMicrophone(it); close() }, close, description = { stringResource(it.descriptionRes) })
        SettingsDialog.VIDEO_CODEC -> ChoiceDialog(stringResource(R.string.video_format), remember { VideoEncoders.offered() }, prefs.videoCodec, { stringResource(it.labelRes) }, { actions.onVideoCodec(it); close() }, close, description = { stringResource(it.descriptionRes) })
        SettingsDialog.AUDIO_CODEC -> ChoiceDialog(stringResource(R.string.audio_format), AudioCodec.entries, prefs.audioCodec, { stringResource(it.labelRes) }, { actions.onAudioCodec(it); close() }, close, description = { stringResource(it.descriptionRes) })
        SettingsDialog.SAVE_STORAGE -> ChoiceDialog(stringResource(R.string.save_to), SaveStorage.entries, prefs.saveFolders.storage, { stringResource(it.labelRes) }, { actions.onSaveStorage(it); close() }, close)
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
            SettingsGroup(stringResource(R.string.group_general)) {
                SettingsItem(Icons.Outlined.Language, stringResource(R.string.language), currentLanguageName(), onClick = { dialog = SettingsDialog.LANGUAGE })
                SettingsItem(Icons.Outlined.LocationOn, stringResource(R.string.save_location), stringResource(R.string.save_location_note), prefs.locationTagging, onCheckedChange = { toggle(SettingToggle.LOCATION, it) })
                SettingsItem(Icons.Outlined.MusicNote, stringResource(R.string.camera_sounds), stringResource(R.string.camera_sounds_note), prefs.cameraSounds, onCheckedChange = { toggle(SettingToggle.CAMERA_SOUNDS, it) })
                SettingsItem(Icons.Outlined.SdStorage, stringResource(R.string.device_storage), storageText(freeSpace, prefs.saveFolders.main, saveTarget))
                // Only with a card in the phone. Without it the row above says where files go.
                if (sdCard != null) {
                    val free = Formatter.formatShortFileSize(context, sdCard.freeBytes)
                    SettingsItem(
                        Icons.Outlined.SdCard, stringResource(R.string.save_to),
                        stringResource(R.string.save_to_note, stringResource(prefs.saveFolders.storage.labelRes), free),
                        onClick = { dialog = SettingsDialog.SAVE_STORAGE },
                    )
                }
                SettingsItem(Icons.Outlined.Folder, stringResource(R.string.save_folder), saveFoldersSummary(prefs.saveFolders), onClick = actions.onOpenSaveFolder)
                SettingsItem(Icons.Outlined.QrCodeScanner, stringResource(R.string.scan_codes), stringResource(R.string.scan_codes_note), prefs.scanQrCodes, onCheckedChange = { toggle(SettingToggle.SCAN_CODES, it) })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.group_composition)) {
                SettingsItem(Icons.Outlined.Straighten, stringResource(R.string.framing_hints), stringResource(R.string.framing_hints_note), prefs.showLeveler, onCheckedChange = { toggle(SettingToggle.LEVELER, it) })
                SettingsItem(Icons.Outlined.GridOn, stringResource(R.string.grid), stringResource(prefs.gridMode.labelRes), onClick = { dialog = SettingsDialog.GRID })
                SettingsItem(Icons.Outlined.Flip, stringResource(R.string.mirror_selfies), stringResource(R.string.mirror_selfies_note), prefs.mirrorSelfies, onCheckedChange = { toggle(SettingToggle.MIRROR_SELFIES, it) })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.group_fast_access)) {
                SettingsItem(Icons.AutoMirrored.Outlined.VolumeUp, stringResource(R.string.volume_key_action), stringResource(prefs.volumeKeyAction.labelRes), onClick = { dialog = SettingsDialog.VOLUME })
                SettingsItem(Icons.Outlined.Cameraswitch, stringResource(R.string.double_tap), stringResource(R.string.double_tap_note), prefs.doubleTapSwitch, onCheckedChange = { toggle(SettingToggle.DOUBLE_TAP, it) })
                SettingsItem(Icons.Outlined.PanTool, stringResource(R.string.palm_timer), stringResource(R.string.palm_timer_note), prefs.gestureTrigger, onCheckedChange = { toggle(SettingToggle.PALM_TIMER, it) })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.mode_photo)) {
                SettingsItem(Icons.Outlined.HdrOn, stringResource(R.string.hdr), if (prefs.limits.hdr == FeatureLevel.OFF) stringResource(R.string.hdr_unavailable) else stringResource(R.string.hdr_note) + (if (prefs.limits.hdr == FeatureLevel.LIGHT) " " + stringResource(R.string.hdr_note_4mp) else ""), prefs.hdrPhotoActive, enabled = prefs.limits.hdr != FeatureLevel.OFF, onCheckedChange = { toggle(SettingToggle.HDR, it) })
                SettingsItem(Icons.Outlined.PhotoSizeSelectLarge, stringResource(R.string.resolution), stringResource(R.string.rear_photo_mode, stringResource(prefs.resolution.labelRes)), onClick = { dialog = SettingsDialog.PHOTO_RESOLUTION })
                SettingsItem(Icons.Outlined.Photo, stringResource(R.string.file_format), stringResource(R.string.rear_photo_mode, stringResource(prefs.saveMode.labelRes)), onClick = { dialog = SettingsDialog.FILE_FORMAT })
                SettingsItem(Icons.Outlined.HdrAuto, stringResource(R.string.ultra_hdr), if (photoColor.ultraHdr) stringResource(R.string.ultra_hdr_note) else stringResource(R.string.ultra_hdr_unavailable), prefs.ultraHdr && photoColor.ultraHdr, enabled = photoColor.ultraHdr, onCheckedChange = { toggle(SettingToggle.ULTRA_HDR, it) })
                SettingsItem(Icons.Outlined.ColorLens, stringResource(R.string.rich_color), if (photoColor.richColor) stringResource(R.string.rich_color_note) else stringResource(R.string.rich_color_unavailable), prefs.richColor && photoColor.richColor, enabled = photoColor.richColor, onCheckedChange = { toggle(SettingToggle.RICH_COLOR, it) })
                SettingsItem(Icons.Outlined.MotionPhotosOn, stringResource(R.string.motion_photo), stringResource(R.string.motion_photo_note), prefs.motionPhoto, onCheckedChange = { toggle(SettingToggle.MOTION_PHOTO, it) })
                SettingsItem(Icons.Outlined.Mic, stringResource(R.string.motion_photo_sound), stringResource(R.string.motion_photo_sound_note), prefs.motionPhoto && prefs.motionPhotoSound && microphoneAllowed, enabled = prefs.motionPhoto, onCheckedChange = { toggle(SettingToggle.MOTION_PHOTO_SOUND, it) })
                SettingsItem(Icons.Outlined.NightsStay, stringResource(R.string.low_light), stringResource(R.string.low_light_note), prefs.lowLightSuggestion, onCheckedChange = { toggle(SettingToggle.LOW_LIGHT, it) })
                // Only on phones that can: a rear camera with a light and autofocus.
                if (focusLightOffered) SettingsItem(Icons.Outlined.CenterFocusStrong, stringResource(R.string.focus_light), stringResource(R.string.focus_light_note, stringResource(prefs.focusLight.labelRes)), onClick = { dialog = SettingsDialog.FOCUS_LIGHT })
                SettingsItem(Icons.Outlined.Portrait, stringResource(R.string.keep_originals), stringResource(R.string.keep_originals_note), prefs.portraitKeepOriginal, onCheckedChange = { toggle(SettingToggle.PORTRAIT_ORIGINAL, it) })
                SettingsItem(Icons.Outlined.Layers, stringResource(R.string.editable_blur), if (prefs.limits.portraitDepth == FeatureLevel.OFF) stringResource(R.string.editable_blur_unavailable) else stringResource(R.string.editable_blur_note), prefs.portraitSaveDepthActive, enabled = prefs.limits.portraitDepth != FeatureLevel.OFF, onCheckedChange = { toggle(SettingToggle.PORTRAIT_DEPTH, it) })
                SettingsItem(Icons.Outlined.AutoAwesome, stringResource(R.string.zoom_enhance), if (zoomEnhanceOffered) stringResource(R.string.zoom_enhance_description) else stringResource(R.string.zoom_enhance_not_offered), prefs.zoomEnhanceActive, enabled = zoomEnhanceOffered, onCheckedChange = { toggle(SettingToggle.ZOOM_ENHANCE, it) })
                SettingsItem(Icons.Outlined.Tune, stringResource(R.string.zoom_enhance_detail), zoomDetailDescription(prefs.zoomEnhanceDetail, autoDetail), enabled = prefs.zoomEnhanceActive, onClick = { dialog = SettingsDialog.ZOOM_DETAIL })
                SettingsItem(Icons.Outlined.Grain, stringResource(R.string.zoom_enhance_denoise), zoomDenoiseDescription(prefs.zoomEnhanceDenoise), enabled = prefs.zoomEnhanceActive, onClick = { dialog = SettingsDialog.ZOOM_DENOISE })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.mode_video)) {
                SettingsItem(Icons.Outlined.HighQuality, stringResource(R.string.resolution), if (frontRecords == videoResolution) videoResolution.value else stringResource(R.string.video_resolution_front, videoResolution.value, frontRecords.value), onClick = { dialog = SettingsDialog.VIDEO_RESOLUTION })
                SettingsItem(Icons.Outlined.Speed, stringResource(R.string.frame_rate), if (offers60) stringResource(shownRate.labelRes) else stringResource(R.string.frame_rate_no_60, stringResource(shownRate.labelRes), videoResolution.value), onClick = { dialog = SettingsDialog.FRAME_RATE })
                SettingsItem(Icons.Outlined.Vibration, stringResource(R.string.stabilization), stringResource(prefs.videoStabilization.labelRes), onClick = { dialog = SettingsDialog.STABILIZATION })
                CalibrationRow()
                // Debuggable builds only, once a video was recorded.
                val clipData = remember(prefs.videoStabilization) { AppStabilizerShare.files(context) }
                if (clipData.isNotEmpty()) {
                    SettingsItem(Icons.Outlined.BugReport, stringResource(R.string.share_stabilization_data), stringResource(R.string.share_stabilization_data_note, clipData.size), onClick = { AppStabilizerShare.share(context) })
                }
                SettingsItem(Icons.Outlined.HdrAuto, stringResource(R.string.hdr_video), stringResource(R.string.hdr_video_note), prefs.hdrVideo, onCheckedChange = { toggle(SettingToggle.HDR_VIDEO, it) })
                SettingsItem(Icons.Outlined.VideoFile, stringResource(R.string.video_format), stringResource(prefs.videoCodec.labelRes), onClick = { dialog = SettingsDialog.VIDEO_CODEC })
                if (opusEncoderAvailable) SettingsItem(Icons.Outlined.AudioFile, stringResource(R.string.audio_format), stringResource(prefs.audioCodec.labelRes), onClick = { dialog = SettingsDialog.AUDIO_CODEC })
                SettingsItem(Icons.Outlined.MicExternalOn, stringResource(R.string.microphone), micStatusText(prefs.microphone, rememberConnectedMics()).text(), onClick = { dialog = SettingsDialog.MICROPHONE })
                MicLevelItem(prefs.micLevelDb, actions.onMicLevel)
                SettingsItem(Icons.Outlined.SettingsVoice, stringResource(R.string.audio_zoom), stringResource(R.string.audio_zoom_note), prefs.audioZoom, onCheckedChange = { toggle(SettingToggle.AUDIO_ZOOM, it) })
                SettingsItem(Icons.Outlined.Brightness4, stringResource(R.string.optimize_fps), stringResource(R.string.optimize_fps_note), prefs.optimizeFps, onCheckedChange = { toggle(SettingToggle.OPTIMIZE_FPS, it) })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.group_appearance)) {
                SettingsItem(Icons.Outlined.Palette, stringResource(R.string.app_icon), stringResource(appIcon.labelRes), onClick = { dialog = SettingsDialog.APP_ICON })
            }
        }
        item {
            SettingsGroup(stringResource(R.string.group_advanced)) {
                SettingsItem(Icons.Outlined.FlashlightOn, stringResource(R.string.timer_light), stringResource(R.string.timer_light_note), prefs.timerLight, onCheckedChange = { toggle(SettingToggle.TIMER_LIGHT, it) })
                SettingsItem(Icons.Outlined.ScubaDiving, stringResource(R.string.underwater), stringResource(R.string.underwater_note), prefs.underwater, onCheckedChange = { toggle(SettingToggle.UNDERWATER, it) })
                SettingsItem(
                    Icons.Outlined.Notifications, stringResource(R.string.whats_new_notifications),
                    if (prefs.whatsNewNotifications && !notificationsAllowed) {
                        stringResource(R.string.whats_new_notifications_blocked)
                    } else {
                        stringResource(R.string.whats_new_notifications_note)
                    },
                    prefs.whatsNewNotifications && notificationsAllowed,
                    onCheckedChange = { toggle(SettingToggle.WHATS_NEW, it) },
                )
                SettingsItem(Icons.Outlined.RestartAlt, stringResource(R.string.run_setup), stringResource(R.string.run_setup_note), onClick = actions.onRunSetup)
                if (BuildConfig.DEBUG) {
                    SettingsItem(Icons.Outlined.BugReport, stringResource(R.string.night_test_data), stringResource(R.string.night_test_data_note), prefs.nightTestData, onCheckedChange = { toggle(SettingToggle.NIGHT_TEST_DATA, it) })
                }
            }
        }

        item { SupportCard(onClick = { actions.onOpenUrl(AppLinks.DONATE) }) }
        item { AppInfoCard(versionName, appIcon) }
        item {
            SettingsGroup(stringResource(R.string.group_about)) {
                SettingsItem(Icons.Outlined.Code, stringResource(R.string.source_code), "github.com/fearmikey/Aspicio-Camera", external = true, onClick = { actions.onOpenUrl(AppLinks.SOURCE_CODE) })
                SettingsItem(Icons.Outlined.NewReleases, stringResource(R.string.whats_new), stringResource(R.string.whats_new_note, versionName), onClick = actions.onOpenWhatsNew)
                SettingsItem(Icons.Outlined.BugReport, stringResource(R.string.report_issue), stringResource(R.string.report_issue_note), external = true, onClick = { actions.onOpenUrl(AppLinks.ISSUES) })
                SettingsItem(Icons.Outlined.Translate, stringResource(R.string.help_translate), stringResource(R.string.help_translate_description), external = true, onClick = { actions.onOpenUrl(AppLinks.TRANSLATE) })
                SettingsItem(Icons.Outlined.Gavel, stringResource(R.string.license), stringResource(R.string.license_note), onClick = { dialog = SettingsDialog.LICENSE })
                SettingsItem(Icons.Outlined.Description, stringResource(R.string.open_source_licenses), stringResource(R.string.open_source_licenses_note), onClick = { dialog = SettingsDialog.OPEN_SOURCE_LICENSES })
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
        Icons.Outlined.ScreenRotationAlt, stringResource(R.string.calibrate_stabilization),
        if (done) calibratedText(context) else stringResource(R.string.calibrate_note),
        onClick = { StabilizerCalibrationActivity.open(context) },
    )
}

/** Debuggable builds also show what was measured. */
@Composable
private fun calibratedText(context: android.content.Context): String {
    val lateMs = GyroDelays.guidedMs(context)
    return if (lateMs != null && ClipTrace.enabled(context)) stringResource(R.string.calibrate_done_value, Decimal(lateMs).format(numberLocale(currentResources())))
    else stringResource(R.string.calibrate_done)
}

/** A Zoom Enhance detail level for its setting row and dialog; Auto names the level it picks here. */
@Composable
private fun zoomDetailDescription(detail: ZoomEnhanceDetail, autoDetail: ZoomEnhanceDetail): String = when (detail) {
    ZoomEnhanceDetail.AUTO -> stringResource(R.string.detail_auto_here, stringResource(autoDetail.labelRes))
    ZoomEnhanceDetail.FAST -> stringResource(R.string.detail_fast)
    ZoomEnhanceDetail.BALANCED -> stringResource(R.string.detail_balanced)
    ZoomEnhanceDetail.MAX -> stringResource(R.string.detail_max_slowest)
}

@Composable
private fun zoomDenoiseDescription(denoise: ZoomEnhanceDenoise): String = when (denoise) {
    ZoomEnhanceDenoise.AUTO -> stringResource(R.string.denoise_auto)
    ZoomEnhanceDenoise.LOW -> stringResource(R.string.denoise_low)
    ZoomEnhanceDenoise.MEDIUM -> stringResource(R.string.denoise_medium)
    ZoomEnhanceDenoise.HIGH -> stringResource(R.string.denoise_high)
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
                contentDescription = stringResource(R.string.opens_in_browser),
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
                    Icons.Outlined.GraphicEq, stringResource(R.string.mic_level_value, decibelText(shown).text()),
                    stringResource(R.string.mic_level_note) +
                        (micLevelHint(shown)?.let { " $it" } ?: ""),
                )
            }
            if (shown != MicLevel.DEFAULT_DB) {
                TextButton(onClick = {
                    shown = MicLevel.DEFAULT_DB
                    onChange(MicLevel.DEFAULT_DB)
                }) { Text(stringResource(R.string.reset)) }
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
                text = stringResource(R.string.version, versionName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.app_promise),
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
        SettingsHeader(stringResource(R.string.group_support))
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
                    Text(stringResource(R.string.donate), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.donate_note),
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 16.sp,
                    )
                }
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = stringResource(R.string.opens_in_browser), modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun LicenseDialog(onViewFull: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Gavel, contentDescription = null) },
        title = { Text(stringResource(R.string.license_title)) },
        text = {
            Text(
                text = stringResource(R.string.license_notice),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(onClick = onViewFull) { Text(stringResource(R.string.license_full)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
private fun OpenSourceLicensesDialog(onViewApache: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Description, contentDescription = null) },
        title = { Text(stringResource(R.string.open_source_licenses)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.open_source_licenses_intro), style = MaterialTheme.typography.bodyMedium)
                ThirdPartyLicenses.forEach { (name, license) ->
                    Column(modifier = Modifier.padding(top = 12.dp)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onViewApache) { Text(stringResource(R.string.license_apache_text)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
fun <T> ChoiceDialog(
    title: String,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    /** Optional second line under each option's label. */
    description: (@Composable (T) -> String)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            val scroll = rememberScrollState()
            // A list longer than the screen opens where the choice is. Only once: its height changes
            // with the lines around it, and jumping again would undo the user's scrolling.
            LaunchedEffect(Unit) {
                val end = snapshotFlow { scroll.maxValue }.first { it in 1 until Int.MAX_VALUE }
                scroll.scrollTo(end * options.indexOf(selected).coerceAtLeast(0) / (options.size - 1).coerceAtLeast(1))
            }
            Column {
            if (scroll.canScrollBackward) HorizontalDivider()
            Column(modifier = Modifier.weight(1f, fill = false).selectableGroup().verticalScroll(scroll)) {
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
            // There is more below: a row that ends exactly at the edge looks like the last one.
            if (scroll.canScrollForward) {
                HorizontalDivider()
                Icon(
                    Icons.Outlined.KeyboardArrowDown, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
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
