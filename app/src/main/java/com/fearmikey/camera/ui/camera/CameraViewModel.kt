package com.fearmikey.camera.ui.camera

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.graphics.scale
import androidx.core.net.toUri
import android.content.ContentResolver
import android.net.Uri
import com.fearmikey.camera.R
import com.fearmikey.camera.data.engine.CaptureEngine
import com.fearmikey.camera.data.engine.DeviceChecker
import com.fearmikey.camera.data.engine.MeteringPointProvider
import com.fearmikey.camera.data.engine.RecordingPreviewTarget
import com.fearmikey.camera.data.engine.analysis.CodeDecoder
import com.fearmikey.camera.data.engine.analysis.CodeScanFrame
import com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame
import com.fearmikey.camera.data.repository.MediaRepository
import com.fearmikey.camera.data.repository.UserPreferencesRepository
import com.fearmikey.camera.domain.model.*
import com.fearmikey.camera.domain.model.CaptureProblem
import com.fearmikey.camera.domain.model.CaptureProblemException
import com.fearmikey.camera.ui.util.StatusMessage
import com.fearmikey.camera.ui.util.UiText
import com.fearmikey.camera.ui.util.errorText
import com.fearmikey.camera.ui.util.hintRes
import com.fearmikey.camera.ui.util.labelRes
import com.fearmikey.camera.ui.util.messageRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.milliseconds

/**
 * The palm timer's latest analyzer result for the HUD. Boxes are raw (normalized to the
 * analysis frame's portrait viewfinder frame, [frameWidth] x [frameHeight]); the HUD smooths,
 * predicts and fades them per display frame (TrackedBox), placed in time by [timeNs].
 * [analyzing] is true while results arrive (the palm timer runs).
 */
data class GestureOverlayState(
    val handBox: androidx.compose.ui.geometry.Rect? = null,
    val faceBox: androidx.compose.ui.geometry.Rect? = null,
    val isTimerPending: Boolean = false,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val timeNs: Long = 0L,
    val analyzing: Boolean = false,
)

class CameraViewModel(
    private val captureEngine: CaptureEngine,
    private val mediaRepository: MediaRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    /** Lock-screen camera: the thumbnail only shows what was captured in this session. */
    secureSession: Boolean = false,
    /** The first-launch setup's device check; null = none (the setup then has nothing to test). */
    private val deviceChecker: DeviceChecker? = null,
    /** Page Scan's multi-shot mode; null = not offered. */
    private val multiShotScanner: com.fearmikey.camera.data.engine.processing.MultiShotScanner? = null,
) : ViewModel(), SensorEventListener {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    /**
     * Torch was picked in a photo mode. Kept here and not in the settings, so the light never comes
     * on by itself: a new start and leaving the app ([onStop]) both begin without it, with the
     * flash setting from before ([torchReturn]).
     */
    private val torchPicked = MutableStateFlow(false)
    private val torchReturn = com.fearmikey.camera.domain.model.TorchReturn()

    /**
     * Live zoom, separate from [uiState] because it changes every frame while pinching or
     * gliding (collecting it doesn't recompose the whole screen). Read `.value` for the latest.
     */
    private val _zoomState = MutableStateFlow(ZoomUiState())
    val zoomState: StateFlow<ZoomUiState> = _zoomState.asStateFlow()

    /**
     * Center crop the viewfinder adds on top of the camera's zoom past its maximum (rear Photo up
     * to 100x, ExtendedZoom; 1 = none). CameraPreview scales the PreviewView by it in the draw phase.
     */
    val viewfinderCrop: StateFlow<Float> = combine(_zoomState, _uiState) { zoom, state ->
        ExtendedZoom.extraCrop(zoom.level, state.capabilities?.zoomRange?.upper ?: 0f)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    /**
     * Panorama corner preview / sweep progress (one update per analysis frame in Panorama),
     * separate from [uiState] for the same reason. Null outside Panorama and between sweeps.
     */
    private val _panoramaProgress = MutableStateFlow<PanoramaProgress?>(null)
    val panoramaProgress: StateFlow<PanoramaProgress?> = _panoramaProgress.asStateFlow()

    /**
     * How far the camera has turned since a hold-still (Night) capture began exposing, in degrees times
     * the zoom ratio (the same turn moves a zoomed-in picture further; x: + = turned right,
     * y: + = tilted down); drives the viewfinder's aim reticle. Zero when idle or without a
     * rotation sensor.
     */
    private val _captureMotion = MutableStateFlow(androidx.compose.ui.geometry.Offset.Zero)
    val captureMotion: StateFlow<androidx.compose.ui.geometry.Offset> = _captureMotion.asStateFlow()
    /** Device->world rotation matrix when the burst began; null when not tracking. */
    private var motionAnchor: FloatArray? = null

    /** The Night merge so far (upright, not mirrored), shown while its frames come in; null before. */
    private val _nightPreview = MutableStateFlow<android.graphics.Bitmap?>(null)
    val nightPreview: StateFlow<android.graphics.Bitmap?> = _nightPreview.asStateFlow()

    /** Device attitude for the horizon (landscape) and top-down levelers. */
    private val _levelState = MutableStateFlow(LevelState())
    val levelState: StateFlow<LevelState> = _levelState.asStateFlow()

    private val _gestureState = MutableStateFlow(GestureOverlayState())
    val gestureState: StateFlow<GestureOverlayState> = _gestureState.asStateFlow()

    /** The camera's own face detection, every preview frame (read by the overlays' trackers). */
    private val _sensorFaces = MutableStateFlow(com.fearmikey.camera.data.engine.analysis.SensorFaces.EMPTY)
    val sensorFaces: StateFlow<com.fearmikey.camera.data.engine.analysis.SensorFaces> = _sensorFaces.asStateFlow()

    private val _orientationState = MutableStateFlow(0)
    val orientationState: StateFlow<Int> = _orientationState.asStateFlow()

    private val _focusState = MutableStateFlow<FocusState?>(null)
    val focusState: StateFlow<FocusState?> = _focusState.asStateFlow()

    /** Latest live-scan frame while a code is in view (outline overlay); null otherwise. */
    private val _codeScanFrame = MutableStateFlow<CodeScanFrame?>(null)
    val codeScanFrame: StateFlow<CodeScanFrame?> = _codeScanFrame.asStateFlow()
    private val dismissedCodes = mutableSetOf<String>()

    /** Live face boxes in Portrait mode (viewfinder overlay); EMPTY outside Portrait. */
    private val _portraitFaces = MutableStateFlow(PortraitFaceFrame.EMPTY)
    val portraitFaces: StateFlow<PortraitFaceFrame> = _portraitFaces.asStateFlow()

    private val _underwaterPreviewTint = MutableStateFlow(false)
    /**
     * Underwater mode is on but the camera can't apply it itself (CaptureEngine.underwaterInCamera):
     * the viewfinder shows a tinted approximation (UnderwaterColor.previewMatrix).
     */
    val underwaterPreviewTint: StateFlow<Boolean> = _underwaterPreviewTint.asStateFlow()

    private fun updateUnderwaterPreviewTint() {
        _underwaterPreviewTint.value = _uiState.value.userPreferences.underwater && !captureEngine.underwaterInCamera()
    }

    /** Scan mode's live document outline (separate from [uiState]: it updates many times a second). */
    private val _documentFrame = MutableStateFlow(com.fearmikey.camera.data.engine.analysis.DocumentFrame.EMPTY)
    val documentFrame: StateFlow<com.fearmikey.camera.data.engine.analysis.DocumentFrame> = _documentFrame.asStateFlow()

    private var sensorManager: SensorManager? = null
    private var rotationSensor: Sensor? = null
    
    // Sensor state (main thread). "Up" is the gravity direction in device coordinates,
    // low-passed as a vector so angles never wrap around.
    private val rotationMatrix = FloatArray(9)
    private val smoothUp = FloatArray(3)
    private var hasUp = false
    /** Camera viewing direction in world coordinates (accelerometer fallback: "up"). */
    private val lookDir = FloatArray(3)
    private var hasLookDir = false
    /**
     * Viewing direction when focus was tapped; turning away from it drops the hold. Null without
     * a hold and under a long-press lock (which stays while the picture is recomposed).
     */
    private var focusAnchor: FloatArray? = null
    /** Counts focus requests and releases, so a late scan result can't touch a newer state. */
    private var focusSeq = 0
    /** Sensor timestamp (ns) since the camera has pointed down, 0 when it isn't. */
    private var faceDownSinceNs = 0L
    
    private var focusJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var timerJob: Job? = null
    private var gestureTriggerJob: Job? = null
    private var secondsRecorded = 0L

    /** A finished sweep is still being stitched; a new one waits so memory stays bounded. */
    private var panoramaStitching = false
    private var panoramaMessageJob: Job? = null

    // QuickTake (long-press shutter in photo mode records a clip).
    private var quickTakePending = false
    private var quickTakeActive = false
    private var quickTakeReturnMode: CameraMode? = null
    private var messageJob: Job? = null

    init {
        // The newest gallery item may be a private photo: never show it over the lock screen.
        if (!secureSession) refreshThumbnail()
        observePreferences()
        setupGestureTrigger()
        setupPanoramaListener()
        captureEngine.setOnCameraReadyListener { onCameraReady() }
        captureEngine.setOnCameraFacingsListener { onCameraFacings(it) }
        // The camera session restarted (settings rebind, back from a Night/HDR/RAW capture):
        // nothing is held any more, so the ring must not claim it is.
        captureEngine.setOnFocusReleasedListener { releaseFocus() }
        captureEngine.setOnLowLightListener { dark -> onLowLight(dark) }
        captureEngine.setOnCaptureProgressListener { p ->
            // Ignore stragglers from a capture that already finished or timed out.
            _uiState.update { if (it.isProcessing && p > it.captureProgress) it.copy(captureProgress = p) else it }
        }
        captureEngine.setOnCaptureStageListener { stage ->
            _uiState.update {
                // Once processing (also set locally by finishCaptureEarly) late frame reports are ignored.
                if (it.isProcessing && it.captureStage?.phase != CapturePhase.PROCESSING) it.copy(captureStage = stage) else it
            }
        }
        captureEngine.setOnNightPreviewListener(isShown = { _nightPreview.subscriptionCount.value > 0 }) { bitmap ->
            if (_uiState.value.isHoldStillCapture) _nightPreview.value = bitmap
        }
        captureEngine.setOnCodeScanListener { frame -> onCodeScanFrame(frame) }
        captureEngine.setOnPortraitFacesListener { frame -> _portraitFaces.value = frame }
        captureEngine.setOnSensorFacesListener { faces -> _sensorFaces.value = faces }
        captureEngine.setOnDocumentListener { frame -> _documentFrame.value = frame }
        captureEngine.setOnRawSkippedListener { showMessage(UiText.of(R.string.no_raw_here), 5000) }
        viewModelScope.launch(Dispatchers.IO) { multiShotScanner?.clearOld() }
        captureEngine.setOnCaptureHandedOffListener {
            // The frame is captured and its photo is finished in the background (Portrait): the
            // shutter is free again, and the thumbnail shows that something is still coming.
            if (activeCapture != null) {
                activeCapture = null
                _uiState.update {
                    it.copy(isProcessing = false, capturePipeline = null, captureProgress = 0f, captureStage = null, pendingSaves = it.pendingSaves + 1)
                }
            }
        }
    }

    /**
     * The capture that holds the shutter ([CameraUiState.isProcessing]); null when idle or once
     * it was handed off to background processing. Main thread only.
     */
    private var activeCapture: Any? = null

    private fun onCodeScanFrame(frame: CodeScanFrame) {
        _codeScanFrame.value = frame.takeIf { it.inView.isNotEmpty() }
        // A dismissed code stays hidden until it has left the view for a while.
        dismissedCodes.retainAll(frame.codes.mapTo(HashSet()) { it.text })
        val shown = frame.codes.filter { it.text !in dismissedCodes }
        val current = _uiState.value.scannedCodes
        // Only push when the set of codes changes; corner updates go through codeScanFrame.
        if (shown.map { it.text } != current.map { it.text }) {
            _uiState.update { it.copy(scannedCodes = shown) }
        }
    }

    /** Hides the current scan suggestion (until those codes leave the view). */
    fun dismissScannedCodes() {
        dismissedCodes += _uiState.value.scannedCodes.map { it.text }
        _uiState.update { it.copy(scannedCodes = emptyList()) }
    }

    /** Opens the result sheet for the codes currently suggested. */
    fun openScannedCodes() {
        val codes = _uiState.value.scannedCodes
        if (codes.isEmpty()) return
        dismissScannedCodes()
        _uiState.update { it.copy(codeSheet = codes) }
    }

    fun closeCodeSheet() = _uiState.update { it.copy(codeSheet = null) }

    /** Decodes QR codes/barcodes in a picked image (Photo Picker) and shows them in the result sheet. */
    fun scanCodesInImage(resolver: ContentResolver, uri: Uri) {
        if (_uiState.value.isScanningImage) return
        _uiState.update { it.copy(isScanningImage = true) }
        viewModelScope.launch {
            val codes = withContext(Dispatchers.Default) { CodeDecoder.decodeImage(resolver, uri) }
            _uiState.update { it.copy(isScanningImage = false, codeSheet = codes.ifEmpty { null }) }
            if (codes.isEmpty()) showMessage(UiText.of(R.string.no_code_found))
        }
    }

    /**
     * Scene brightness from the engine. With "Auto Night" the dark state switches the next
     * Photo shot to the Night pipeline (no chip); otherwise it offers Night mode if enabled.
     */
    private fun onLowLight(dark: Boolean) {
        _uiState.update {
            val prefs = it.userPreferences
            it.copy(
                isLowLight = dark,
                lowLightSuggested = dark && prefs.lowLightSuggestion && prefs.lightMode != LightMode.AUTO_NIGHT_SIGHT,
            )
        }
    }

    fun acceptNightSuggestion() {
        _uiState.update { it.copy(lowLightSuggested = false) }
        setMode(CameraMode.NIGHT_SIGHT)
    }

    fun dismissNightSuggestion() = _uiState.update { it.copy(lowLightSuggested = false) }

    /** Hardware volume keys. Returns true if the key was consumed. */
    fun onVolumeKey(up: Boolean, held: Boolean = false): Boolean = when (_uiState.value.userPreferences.volumeKeyAction) {
        VolumeKeyAction.SHUTTER -> { toggleCapture(); true }
        VolumeKeyAction.ZOOM -> {
            // Step from where a running glide is heading so repeated presses accumulate.
            animateZoomTo(ZoomMotion.keyTarget(liveZoom(), _zoomState.value.target, up, held = held && recordsLiveZoom()))
            true
        }
        VolumeKeyAction.VOLUME -> false
    }

    /** The sheet about the palm timer was closed; it doesn't come back. */
    fun dismissPalmTimerIntro() {
        viewModelScope.launch { userPreferencesRepository.setPalmTimerIntroSeen() }
    }

    fun updateHdrPhoto(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateHdrPhoto(enabled) }
    fun updateUltraHdr(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateUltraHdr(enabled) }
    fun updateRichColor(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateRichColor(enabled) }
    fun updateZoomEnhance(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateZoomEnhance(enabled) }
    fun updateVideoFrameRate(rate: VideoFrameRate) = viewModelScope.launch { userPreferencesRepository.updateVideoFrameRate(rate) }
    fun updateVideoCodec(codec: com.fearmikey.camera.domain.model.VideoCodec) = viewModelScope.launch { userPreferencesRepository.updateVideoCodec(codec) }
    fun updateHdrVideo(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateHdrVideo(enabled) }
    fun updateOptimizeFps(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateOptimizeFps(enabled) }
    fun updateAudioZoom(enabled: Boolean) = viewModelScope.launch { userPreferencesRepository.updateAudioZoom(enabled) }
    fun updateMicLevel(db: Int) = viewModelScope.launch { userPreferencesRepository.updateMicLevel(db) }
    fun updatePortraitAperture(fNumber: Float) = viewModelScope.launch { userPreferencesRepository.updatePortraitAperture(fNumber) }
    fun updateSlowMotionFps(fps: Int) = viewModelScope.launch { userPreferencesRepository.updateSlowMotionFps(fps) }

    /** Live view for Camera2 recordings (Slow motion, Time lapse), from the UI's TextureView. */
    fun setRecordingPreview(target: RecordingPreviewTarget?) = captureEngine.setRecordingPreview(target)

    /** Slow motion on a camera without high-speed video: say so on entering the mode, not only on record. */
    private fun showSlowMotionHint() {
        val state = _uiState.value
        if (state.currentMode == CameraMode.SLOW_MO && state.slowMotionRates.isEmpty()) {
            showMessage(
                if (state.isFrontCamera) UiText.of(R.string.slow_motion_not_on_front)
                else UiText.of(R.string.slow_motion_unsupported)
            )
        }
    }

    private fun onCameraReady() {
        val capabilities = captureEngine.getCapabilities()
        updateUnderwaterPreviewTint()
        _uiState.update {
            val withCaps = it.copy(capabilities = capabilities, videoViaCamera2 = captureEngine.videoNeedsCamera2)
            withCaps.copy(
                // Kept while the front camera is open, so Torch is still there after flipping back.
                hasFlashUnit = if (it.isFrontCamera || capabilities == null) it.hasFlashUnit else capabilities.hasFlashUnit,
                zoomPresets = zoomPolicy(withCaps).presets,
                zoomLabelScale = capabilities?.zoomLabelScale ?: 1f,
            )
        }
        val ready = _uiState.value
        if (capabilities != null && !ready.isFrontCamera && ready.rearLensId == null) {
            // The default back camera's zoom range and presets: the lens row keeps showing them
            // while another lens is open.
            mainRearCapabilities = capabilities
            if (!rearLensesScanned) {
                rearLensesScanned = true
                viewModelScope.launch {
                    val lenses = withContext(Dispatchers.Default) { captureEngine.getRearLenses() }
                    _uiState.update { it.copy(rearLenses = lenses) }
                    refreshLensRow()
                }
            }
        }
        refreshLensRow()
        // Off the main thread: the first lookup per camera reads every camera's characteristics.
        viewModelScope.launch {
            val slowMotionRates = withContext(Dispatchers.Default) { captureEngine.getSlowMotionFrameRates() }
            if (slowMotionRates != _uiState.value.slowMotionRates) {
                _uiState.update { it.copy(slowMotionRates = slowMotionRates) }
                showSlowMotionHint()
            }
        }
        // What Astro can do on this lens (also read off the main thread).
        viewModelScope.launch {
            val astroCaps = withContext(Dispatchers.Default) { runCatching { captureEngine.getAstroCapabilities() }.getOrNull() }
            if (astroCaps != _uiState.value.astroCapabilities) _uiState.update { it.copy(astroCapabilities = astroCaps) }
        }
        if (pendingDefaultZoom && capabilities != null) {
            pendingDefaultZoom = false
            // A lens-row button may ask for a zoom on the camera it just opened (main lens "2x").
            val requested = pendingLensZoom
            pendingLensZoom = null
            applyZoom(requested ?: zoomPolicy().defaultRatio)
        }
        if (quickTakePending) {
            quickTakePending = false
            quickTakeActive = true
            startVideo()
        }
        // A lens without a light: Torch ends here instead of coming back on a later lens.
        if (capabilities != null && !_uiState.value.hasFlashUnit && torchPicked.value) endTorch()
        applyTorch()
    }

    /** The rear light follows the flash setting: Torch in photo modes, "On" in video modes. */
    private fun applyTorch() = captureEngine.setTorchEnabled(_uiState.value.modeCaps.torchOn)

    /**
     * Keeps state consistent with what the current mode supports: the manual controls panel
     * closes where the capture path ignores it (Night, Long exposure, HDR, Panorama, Camera2
     * video), and the torch follows the mode.
     */
    private fun enforceModeCapabilities() {
        val state = _uiState.value
        if (state.isProMode) {
            // The row stays open where it still offers something (e.g. Video -> Slow motion keeps
            // exposure and speed); manual ISO/shutter/focus/WB only reach the engine where honored.
            if (!state.modeCaps.offersAdjustments) setProModeEnabled(false) else syncEngineProMode()
        }
        applyTorch()
    }

    /**
     * Quick flash toggle in the top bar, cycling through what this mode offers
     * (ModeCapabilities.lightModes): Photo Off -> Auto Night -> Auto flash -> On -> Torch,
     * Portrait and Page Scan without Auto Night, video modes torch Off <-> On.
     */
    fun cycleFlash() {
        val next = _uiState.value.modeCaps.nextLightMode() ?: return
        setLightMode(next, torchReturn.onTap(_uiState.value.userPreferences.lightMode, next))
    }

    /** Brightness slider shown after tap-to-focus. */
    fun setExposureIndex(index: Int) {
        val range = _uiState.value.capabilities?.exposureRange ?: return
        val clamped = index.coerceIn(range.lower, range.upper)
        if (clamped == _uiState.value.exposureIndex) return
        _uiState.update { it.copy(exposureIndex = clamped) }
        captureEngine.setExposureCompensation(clamped)
        // Keep the focus ring (and slider) visible while the user adjusts.
        scheduleFocusDismiss()
    }

    fun updateVideoResolution(resolution: VideoResolution) {
        viewModelScope.launch { userPreferencesRepository.updateVideoResolution(resolution) }
    }

    fun updateVideoStabilization(mode: VideoStabilization) {
        viewModelScope.launch { userPreferencesRepository.updateVideoStabilization(mode) }
    }

    /** Returns all manual controls to automatic. */
    fun resetProConfig() = updateProConfig(ProConfig())

    /** Shows a short status message in the top pill. */
    private fun showMessage(text: UiText, durationMs: Long = 2500) {
        messageJob?.cancel()
        val message = StatusMessage(text)
        _uiState.update { it.copy(backgroundTaskMessage = message) }
        messageJob = viewModelScope.launch {
            delay(durationMs)
            if (_uiState.value.backgroundTaskMessage == message) {
                _uiState.update { it.copy(backgroundTaskMessage = null) }
            }
        }
    }

    /** A photo or video went to the phone although the SD card is chosen. */
    fun onCardProblem(problem: CardProblem) = showMessage(UiText.of(problem.messageRes), 5000)

    /** Device rotation from an OrientationEventListener (Surface.ROTATION_*). */
    fun setDeviceRotation(rotation: Int) {
        captureEngine.setTargetRotation(rotation)
    }

    fun onResume() {
        startLeveler()
        // Nothing binds anew on returning, but a camera may have come or gone meanwhile.
        captureEngine.cameraFacings()?.let { onCameraFacings(it) }
    }

    /**
     * The app left the screen (full settings, another app, screen off). The camera closes and
     * reopens at 1x, so a zoom picked before would only live on in the zoom row: start over at
     * the mode's starting zoom instead (what the engine reapplies when the camera reopens).
     * Torch ends, so coming back never turns the light on; the flash setting from before is back.
     */
    fun onStop() {
        endTorch()
        // The camera is taken away in the background: end an Astro session cleanly (its frames stay).
        stopAstroSession()
        cancelZoomMove()
        _zoomState.update { it.copy(target = null) }
        if (_uiState.value.capabilities == null) {
            pendingDefaultZoom = true
        } else {
            applyZoom(zoomPolicy().defaultRatio)
        }
    }

    fun onPause() {
        sensorManager?.unregisterListener(this)
        if (_uiState.value.isRecording) stopVideo()
        burstLeft = true
        burstStop()
        captureEngine.cancelFocusLight()
        cancelTimer()
        // The camera closes in the background and reopens on continuous autofocus.
        releaseFocus()
    }

    private fun observePreferences() {
        viewModelScope.launch {
            combine(userPreferencesRepository.userPreferencesFlow, torchPicked) { prefs, torch ->
                if (torch) prefs.copy(lightMode = LightMode.TORCH) else prefs
            }.collect { prefs ->
                val prevShowLeveler = _uiState.value.userPreferences.showLeveler
                _uiState.update { it.copy(userPreferences = prefs, preferencesLoaded = true) }
                captureEngine.applySettings(prefs)
                updateUnderwaterPreviewTint()
                captureEngine.setFlashMode(prefs.effectiveFlashMode)
                enforceModeCapabilities()
                captureEngine.setGestureTriggerEnabled(prefs.gestureTrigger)
                // No more detections arrive once the palm timer is off: drop the last boxes.
                if (!prefs.gestureTrigger) clearGestureOverlay()
                
                if (prefs.showLeveler && !prevShowLeveler) {
                    startLeveler()
                } else if (!prefs.showLeveler && prevShowLeveler) {
                    stopLeveler()
                }
            }
        }
    }

    /** The first-launch setup's device check (ui/onboarding): its progress, then its result. */
    private val _deviceCheck = MutableStateFlow(DeviceCheckUiState())
    val deviceCheck: StateFlow<DeviceCheckUiState> = _deviceCheck.asStateFlow()

    /** Runs the device check (one at a time) and stores its verdict on Zoom Enhance. */
    fun runDeviceCheck() {
        val checker = deviceChecker ?: return
        if (_deviceCheck.value.running) return
        _deviceCheck.value = DeviceCheckUiState(running = true)
        viewModelScope.launch {
            val report = checker.run { step -> _deviceCheck.update { it.copy(step = step) } }
            userPreferencesRepository.updateZoomEnhanceSupport(report.zoomEnhance.support)
            _deviceCheck.value = DeviceCheckUiState(report = report)
        }
    }

    /** The setup is finished or skipped: the camera shows from now on. */
    fun completeOnboarding() {
        viewModelScope.launch { userPreferencesRepository.completeOnboarding() }
    }

    fun updateAspectRatio(aspectRatio: AspectRatio) {
        viewModelScope.launch { userPreferencesRepository.updateAspectRatio(aspectRatio) }
    }

    fun updateTimer(timer: TimerMode) {
        viewModelScope.launch { userPreferencesRepository.updateTimer(timer) }
    }

    /** Picked from the list in the settings sheet. */
    fun updateLightMode(mode: LightMode) =
        setLightMode(mode, torchReturn.onPick(_uiState.value.userPreferences.lightMode, mode))

    /** [stored] is what the settings keep: [mode] itself, or for Torch the setting that comes back after it. */
    private fun setLightMode(mode: LightMode, stored: LightMode) {
        torchPicked.value = mode == LightMode.TORCH
        viewModelScope.launch { userPreferencesRepository.updateLightMode(stored) }
    }

    private fun endTorch() {
        torchPicked.value = false
        torchReturn.onEnd()
    }

    fun updateMacroFocus(mode: MacroMode) {
        viewModelScope.launch { userPreferencesRepository.updateMacroFocus(mode) }
    }

    fun updateResolution(resolution: ResolutionMode) {
        viewModelScope.launch { userPreferencesRepository.updateResolution(resolution) }
    }

    fun updateSaveMode(saveMode: ImageSaveMode) {
        viewModelScope.launch { userPreferencesRepository.updateSaveMode(saveMode) }
    }

    fun updateGridMode(mode: GridMode) {
        viewModelScope.launch { userPreferencesRepository.updateGridMode(mode) }
    }

    fun toggleLeveler() {
        viewModelScope.launch {
            userPreferencesRepository.updateShowLeveler(!_uiState.value.userPreferences.showLeveler)
        }
    }

    fun toggleLocationTagging() {
        viewModelScope.launch {
            userPreferencesRepository.updateLocationTagging(!_uiState.value.userPreferences.locationTagging)
        }
    }

    fun setShowSettingsSheet(show: Boolean) {
        // Settings can rebind the camera, which would end a recording or a sweep.
        val state = _uiState.value
        if (show && (state.isRecording || state.isPanoramaCapturing || state.astroSession != null)) return
        _uiState.update { it.copy(showSettingsSheet = show) }
    }

    private var currentLifecycleOwner: LifecycleOwner? = null
    private var currentSurfaceProvider: Preview.SurfaceProvider? = null

    fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner, 
        surfaceProvider: Preview.SurfaceProvider,
        meteringPointProvider: MeteringPointProvider = { _, _, _ -> null }
    ) {
        currentLifecycleOwner = lifecycleOwner
        currentSurfaceProvider = surfaceProvider
        
        val selector = selectorFor(_uiState.value.isFrontCamera)

        currentMeteringPointProvider = meteringPointProvider
        // Capabilities are refreshed in onCameraReady() once binding completes.
        captureEngine.bindToLifecycle(lifecycleOwner, surfaceProvider, selector, meteringPointProvider)
    }

    private var currentMeteringPointProvider: MeteringPointProvider = { _, _, _ -> null }

    /**
     * The camera screen left the activity (Settings > Run setup again shows the setup in its
     * place): close the camera. The next viewfinder binds it again.
     */
    fun releaseCamera() {
        if (currentSurfaceProvider == null) return
        currentLifecycleOwner = null
        currentSurfaceProvider = null
        captureEngine.unbind()
    }

    /**
     * The viewfinder stayed black (ViewfinderWatchdog) or froze (FreezeWatch) although CameraX should be streaming:
     * unbind and bind the camera again, what leaving the app and coming back would do.
     */
    fun restartViewfinder() {
        val state = _uiState.value
        if (state.isRecording || state.isProcessing || state.isPanoramaCapturing || state.astroSession != null) return
        val owner = currentLifecycleOwner ?: return
        val surfaceProvider = currentSurfaceProvider ?: return
        android.util.Log.w("CameraViewModel", "Viewfinder stalled: restarting the camera")
        captureEngine.unbind()
        bindToLifecycle(owner, surfaceProvider, currentMeteringPointProvider)
    }

    /** See [CaptureEngine.recordingCrop]. */
    val recordingCrop: StateFlow<Float> = captureEngine.recordingCrop

    /** See [CaptureEngine.steadyViewfinder]. */
    fun steadyViewfinder(
        nanos: Long, next: Boolean, roomRight: Double, roomDown: Double,
        out: com.fearmikey.camera.domain.stabilizer.ViewfinderSteadier.Shift,
    ): Boolean = captureEngine.steadyViewfinder(nanos, next, roomRight, roomDown, out)

    /** See [CaptureEngine.wideVideoViewfinder]. */
    val wideVideoViewfinder: StateFlow<Boolean> = captureEngine.wideVideoViewfinder

    /** See [CaptureEngine.soundWarning]. */
    val soundWarning: StateFlow<com.fearmikey.camera.domain.model.SoundWarning> = captureEngine.soundWarning

    /** For [com.fearmikey.camera.domain.model.FreezeWatch]. */
    fun deliveredFrames(): Long = captureEngine.deliveredFrames()

    fun toggleCamera() {
        val state = _uiState.value
        if (state.canFlipCamera) openCamera(front = !state.isFrontCamera)
    }

    /** The flip button only shows with a camera on both sides; without the wanted one the other opens. */
    private fun onCameraFacings(facings: com.fearmikey.camera.domain.model.CameraFacings) {
        _uiState.update { it.copy(canFlipCamera = facings.canFlip) }
        val front = _uiState.value.isFrontCamera
        val usable = facings.usableFront(front)
        if (usable != front) openCamera(usable)
    }

    private fun openCamera(front: Boolean) {
        val state = _uiState.value
        if (state.isRecording || state.isProcessing || state.isPanoramaCapturing || state.astroSession != null) return
        cancelZoomMove()
        _uiState.update { it.copy(isFrontCamera = front) }
        _zoomState.value = ZoomUiState()
        // The other camera opens at 1x; onCameraReady moves it to the mode's starting zoom.
        pendingDefaultZoom = true
        resetPerModeState()
        
        val lifecycleOwner = currentLifecycleOwner
        val surfaceProvider = currentSurfaceProvider
        
        if ((lifecycleOwner != null) && (surfaceProvider != null)) {
            captureEngine.bindToLifecycle(lifecycleOwner, surfaceProvider, selectorFor(front), currentMeteringPointProvider)
        }
        refreshLensRow()
    }

    // ---------------------------------------------------------------------
    // Lens switching (issue #19): rear lenses outside the default camera
    // ---------------------------------------------------------------------

    /** The default back camera's capabilities (its presets stay in the lens row on other lenses). */
    private var mainRearCapabilities: com.fearmikey.camera.domain.model.CameraHardwareCapabilities? = null
    private var rearLensesScanned = false
    /** Zoom to apply once the camera chosen in the lens row has opened (instead of the default). */
    private var pendingLensZoom: Float? = null

    /** Front camera, the chosen extra rear lens, or the default back camera. */
    private fun selectorFor(front: Boolean): CameraSelector {
        if (front) return CameraSelector.DEFAULT_FRONT_CAMERA
        val state = _uiState.value
        val lens = state.rearLenses.firstOrNull { it.id == state.rearLensId }
        return lens?.let { com.fearmikey.camera.data.engine.LensSelectors.forId(it.id, it.zoom) }
            ?: CameraSelector.DEFAULT_BACK_CAMERA
    }

    /** Panorama stitching and Portrait's zoom policy assume the default camera's main lens. */
    private fun modeUsesMainLens(mode: CameraMode) = mode == CameraMode.PANORAMA || mode == CameraMode.PORTRAIT

    /**
     * Recomputes [CameraUiState.lensRow]: the extra lenses plus the default camera's presets for
     * the current mode, on the rear camera, outside Panorama and Portrait; empty otherwise (the
     * plain zoom presets show, as on phones where the default camera reaches every lens).
     */
    private fun refreshLensRow() {
        val state = _uiState.value
        val main = mainRearCapabilities
        val row = if (state.rearLenses.isEmpty() || state.isFrontCamera || main == null || modeUsesMainLens(state.currentMode)) {
            emptyList()
        } else {
            val policy = ZoomPolicy.forMode(
                mode = state.currentMode,
                isFront = false,
                minZoom = main.zoomRange.lower,
                maxZoom = main.zoomRange.upper,
                lensPresets = main.zoomPresets,
                labelScale = main.zoomLabelScale,
            )
            com.fearmikey.camera.domain.model.LensRow.entries(
                state.rearLenses, policy.presets, main.zoomLabelScale, ZoomPolicy.longestLens(main.zoomPresets),
            )
        }
        if (row != state.lensRow) _uiState.update { it.copy(lensRow = row) }
    }

    /**
     * A lens-row button: [entry] on the open camera glides to its zoom; on another camera the
     * camera switches (CameraX rebinds, so the viewfinder blinks like a camera flip) and opens
     * at that zoom.
     */
    fun selectLensEntry(entry: com.fearmikey.camera.domain.model.LensRow.Entry) {
        val state = _uiState.value
        if (entry.lensId == state.rearLensId) {
            selectZoomPreset(entry.ratio)
            return
        }
        selectRearLens(entry.lensId, entry.ratio)
    }

    /** Switches photo and video to rear lens [lensId] (null = the default camera) at [zoom], or its starting zoom. */
    private fun selectRearLens(lensId: String?, zoom: Float? = null) {
        val state = _uiState.value
        if (state.isFrontCamera || state.isRecording || state.isProcessing || state.isPanoramaCapturing) return
        if (lensId == state.rearLensId) return
        if (lensId != null && state.rearLenses.none { it.id == lensId }) return
        cancelZoomMove()
        _uiState.update { it.copy(rearLensId = lensId, capabilities = null, videoViaCamera2 = false) }
        _zoomState.value = ZoomUiState()
        pendingDefaultZoom = true
        pendingLensZoom = zoom
        releaseFocus()
        val owner = currentLifecycleOwner
        val surface = currentSurfaceProvider
        if (owner != null && surface != null) {
            captureEngine.bindToLifecycle(owner, surface, selectorFor(false), currentMeteringPointProvider)
        }
    }

    fun setCaptureType(type: CaptureType) =
        switchCaptureType(type, if (type == CaptureType.PHOTO) CameraMode.PHOTO else CameraMode.VIDEO)

    /** Photo-row mode last used (Back from a video mode returns there). */
    private var lastPhotoMode = CameraMode.PHOTO

    /**
     * System Back steps out of whatever is open or running before it leaves the camera, one
     * thing per press: a timer countdown is canceled, the manual controls close, a recording
     * stops (and is saved), a panorama sweep finishes (and is stitched), and a slow capture (the
     * ones with the full-screen progress) swallows the press. Then: from a video mode, back to
     * the photo mode you came from; from any other photo mode, back to Photo. The UI only routes
     * Back here when [handlesBack]; otherwise it leaves.
     */
    fun onBack() {
        val state = _uiState.value
        when {
            state.astroSession != null -> stopAstroSession()
            state.timerCountdown != null -> cancelTimer()
            state.multiShot != null -> cancelMultiShot()
            state.isProMode -> setProModeEnabled(false)
            state.isRecording -> stopVideo()
            state.isPanoramaCapturing -> stopPanoramaCapture()
            // Leaving or switching modes now would lose the shot being captured or merged.
            state.isSlowCapture -> Unit
            state.captureType == CaptureType.VIDEO -> switchCaptureType(CaptureType.PHOTO, lastPhotoMode)
            else -> setMode(CameraMode.PHOTO)
        }
    }

    /** Back has something to do here (see [onBack]); false only when idle in Photo, where it leaves. */
    fun handlesBack(state: CameraUiState): Boolean =
        state.timerCountdown != null || state.isProMode || state.isRecording || state.isPanoramaCapturing ||
            state.isSlowCapture || state.astroSession != null || state.currentMode != CameraMode.PHOTO

    private fun switchCaptureType(type: CaptureType, nextMode: CameraMode) {
        val state = _uiState.value
        // A slow capture has taken the camera from CameraX; a mode change would rebind under it.
        if (state.isRecording || state.isPanoramaCapturing || state.isSlowCapture || state.astroSession != null) return
        if (state.captureType == type && state.currentMode == nextMode) return
        if (state.multiShot != null) return cancelMultiShot { switchCaptureType(type, nextMode) }
        if (nextMode in CameraModes.photo) lastPhotoMode = nextMode
        _uiState.update {
            it.copy(
                captureType = type, currentMode = nextMode,
                lowLightSuggested = false, scannedCodes = emptyList(),
            )
        }
        _panoramaProgress.value = null
        captureEngine.setMode(nextMode)
        if (modeUsesMainLens(nextMode)) selectRearLens(null)
        onModeZoomChanged(state.currentMode)
        resetPerModeState()
        enforceModeCapabilities()
        refreshLensRow()
    }

    fun setMode(mode: CameraMode) {
        if (_uiState.value.isRecording || _uiState.value.isPanoramaCapturing || _uiState.value.isSlowCapture ||
            _uiState.value.astroSession != null ||
            _uiState.value.scanReview != null
        ) return
        val previous = _uiState.value.currentMode
        if (mode == previous) return
        if (_uiState.value.multiShot != null) return cancelMultiShot { setMode(mode) }
        if (mode in CameraModes.photo) lastPhotoMode = mode
        _uiState.update { it.copy(currentMode = mode, lowLightSuggested = false, scannedCodes = emptyList()) }
        _panoramaProgress.value = null
        captureEngine.setMode(mode)
        if (modeUsesMainLens(mode)) selectRearLens(null)
        onModeZoomChanged(previous)
        resetPerModeState()
        enforceModeCapabilities()
        showSlowMotionHint()
        refreshLensRow()
    }

    /**
     * Settings that belong to what you were just shooting don't follow you into another mode or
     * camera (they used to carry over invisibly): brightness back to 0, the tap-focus lock
     * released, the manual controls panel closed (its values are kept for when it is reopened),
     * and the palm-timer boxes cleared. Also explains HDR/RAW being off on the front camera.
     */
    private fun resetPerModeState() {
        // A running timer would go off in a mode that has none (Video, Panorama).
        if (!_uiState.value.modeCaps.supportsTimer) cancelTimer()
        if (_uiState.value.exposureIndex != 0) {
            _uiState.update { it.copy(exposureIndex = 0) }
            captureEngine.setExposureCompensation(0)
        }
        releaseFocus()
        if (_uiState.value.isProMode) setProModeEnabled(false)
        clearGestureOverlay()
        showFrontCameraHint()
    }

    /** Front camera in Photo: HDR and RAW + JPEG don't apply there (ModeCapabilities). Say so once per flip. */
    private var frontHintShown = false

    private fun showFrontCameraHint() {
        val state = _uiState.value
        if (!state.isFrontCamera) {
            frontHintShown = false
            return
        }
        if (frontHintShown || state.currentMode != CameraMode.PHOTO) return
        val prefs = state.userPreferences
        val raw = prefs.saveMode == ImageSaveMode.RAW_JPEG
        val unavailable = when {
            prefs.hdrPhotoActive && raw -> R.string.front_no_hdr_raw
            prefs.hdrPhotoActive -> R.string.front_no_hdr
            raw -> R.string.front_no_raw
            else -> return
        }
        frontHintShown = true
        showMessage(UiText.of(unavailable))
    }

    /** Drops the palm-timer hand/face boxes (they otherwise stay on screen once analysis stops). */
    private fun clearGestureOverlay() {
        gestureTriggerJob?.cancel()
        gestureTriggerJob = null
        _gestureState.value = GestureOverlayState()
    }

    /**
     * Portrait has its own zoom range, presets and starting zoom (ZoomPolicy: 2x on the rear
     * camera, like Google Camera): glide there on entry, and back to the default on exit.
     * Panorama always starts at the default (1x): a sweep at 5x needs dozens of frames.
     */
    private fun onModeZoomChanged(previous: CameraMode) {
        val state = _uiState.value
        val zoom = _zoomState.value.level
        val policy = zoomPolicy(state)
        _uiState.update { it.copy(zoomPresets = policy.presets) }
        val portraitChanged = (previous == CameraMode.PORTRAIT) != (state.currentMode == CameraMode.PORTRAIT)
        val enteredPanorama = state.currentMode == CameraMode.PANORAMA && previous != CameraMode.PANORAMA
        when {
            state.capabilities == null -> pendingDefaultZoom = true
            portraitChanged || (enteredPanorama && zoom != policy.defaultRatio) ->
                animateZoomTo(policy.defaultRatio)
            policy.clamp(zoom) != zoom -> applyZoom(zoom)
        }
    }

    /** Zoom limits, presets and starting zoom for the current mode and camera. */
    private fun zoomPolicy(state: CameraUiState = _uiState.value): ZoomPolicy {
        val caps = state.capabilities
        return ZoomPolicy.forMode(
            mode = state.currentMode,
            isFront = state.isFrontCamera,
            minZoom = caps?.zoomRange?.lower ?: 0.5f,
            maxZoom = caps?.zoomRange?.upper ?: 10f,
            lensPresets = caps?.zoomPresets ?: listOf(1f),
            labelScale = caps?.zoomLabelScale ?: 1f,
        )
    }

    /** Apply the mode's starting zoom once the camera reports its capabilities. */
    private var pendingDefaultZoom = true

    fun takePicture() {
        // The shutter (or volume key) ends a running Astro session.
        if (_uiState.value.astroSession != null) {
            stopAstroSession()
            return
        }
        if (timerJob != null) {
            cancelTimer()
            return
        }
        val state = _uiState.value
        if (state.isProcessing || state.multiShot?.askDiscard == true) return

        // No timer where it makes no sense (Panorama: the same tap also stops a sweep).
        val timerMode = state.userPreferences.timer
        if (timerMode != TimerMode.OFF && state.modeCaps.supportsTimer) {
            startTimer(timerMode.seconds)
        } else {
            performCapture()
        }
    }

    private fun startTimer(seconds: Int) {
        timerJob?.cancel()
        captureEngine.endFocusLight()
        _uiState.update { it.copy(timerCountdown = seconds) }
        timerJob = viewModelScope.launch {
            var remaining = seconds
            val timerLightEnabled = _uiState.value.userPreferences.timerLight
            while (remaining > 0) {
                captureEngine.playTimerTickSound()
                if (timerLightEnabled) {
                    // With the light already on, the blink is a short gap instead.
                    captureEngine.setTorchEnabled(!_uiState.value.modeCaps.torchOn)
                    delay(100.milliseconds)
                    applyTorch()
                    delay(900.milliseconds)
                } else {
                    delay(1000.milliseconds)
                }
                remaining--
                _uiState.update { it.copy(timerCountdown = if (remaining > 0) remaining else null) }
            }
            timerJob = null
            performCapture()
        }
    }

    private fun cancelTimer() {
        if (timerJob != null) {
            timerJob?.cancel()
            timerJob = null
            // It may have stopped in the middle of a timer light blink.
            applyTorch()
        }
        _uiState.update { it.copy(timerCountdown = null) }
    }

    /** The shutter was pressed right after a tap with the focus light: the photo waits for the exposure without it. */
    private var shutterWaits = false

    private fun afterFocusLight(shoot: () -> Unit) {
        if (shutterWaits) return
        shutterWaits = true
        captureEngine.endFocusLight { cameraStillThere ->
            shutterWaits = false
            if (cameraStillThere) shoot()
        }
    }

    private fun performCapture() = afterFocusLight(::captureNow)

    private fun captureNow() {
        if (_uiState.value.currentMode == CameraMode.PANORAMA) {
            handlePanoramaCapture()
            return
        }
        if (_uiState.value.currentMode == CameraMode.ASTRO) {
            startAstroSession()
            return
        }

        // One capture at a time (shutter, volume key, palm timer).
        if (_uiState.value.isProcessing) return
        torchReturn.onPhoto(_uiState.value.userPreferences.lightMode)
        if (_uiState.value.currentMode == CameraMode.SCAN) {
            captureScan()
            return
        }
        // Snapshot the pipeline now: the scene state may change while the burst runs. A Zoom
        // Enhance burst is a Camera2 capture while its frames are shot.
        val zoomBurst = _uiState.value.modeCaps.pipeline == CapturePipeline.PHOTO && captureEngine.plansZoomBurst()
        val touchNs = System.nanoTime()
        _nightPreview.value = null
        // The countdown is part of the same update, so it runs from the first frame after the touch.
        val hold = if (!zoomBurst && _uiState.value.modeCaps.pipeline.showsHoldStillUi) captureEngine.expectHold(touchNs) else null
        _uiState.update {
            val pipeline = if (zoomBurst) CapturePipeline.ZOOM_BURST else it.modeCaps.pipeline
            it.copy(
                isProcessing = true, capturePipeline = pipeline, captureNumber = it.captureNumber + 1,
                captureProgress = 0f, captureStage = hold,
            )
        }
        val capture = Any()
        activeCapture = capture
        // True when this capture still holds the shutter; false when it was handed off (the
        // shutter state may belong to a later capture by now, so only the pending count changes).
        fun finishHoldingShutter(): Boolean = (activeCapture === capture).also { if (it) activeCapture = null }
        val shutterSound = ShutterSound(captureEngine::playShutterSound)
        captureEngine.capturePhoto(
            onTaken = shutterSound::onTaken,
            onSuccess = { uriString ->
                shutterSound.onSuccess()
                val uri = uriString.toUri()
                val heldShutter = finishHoldingShutter()
                _uiState.update {
                    if (heldShutter) {
                        it.copy(lastCapturedUri = uri, isProcessing = false, capturePipeline = null, captureProgress = 0f, captureStage = null)
                    } else {
                        it.copy(lastCapturedUri = uri, pendingSaves = (it.pendingSaves - 1).coerceAtLeast(0))
                    }
                }
                // Delay refresh to allow MediaStore to index the new file
                viewModelScope.launch {
                    delay(500.milliseconds)
                    refreshThumbnail()
                }
            },
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Capture failed", error)
                val heldShutter = finishHoldingShutter()
                _uiState.update {
                    if (heldShutter) {
                        it.copy(isProcessing = false, capturePipeline = null, captureProgress = 0f, captureStage = null)
                    } else {
                        it.copy(pendingSaves = (it.pendingSaves - 1).coerceAtLeast(0))
                    }
                }
                showMessage(UiText.of(R.string.capture_failed))
            }
        )
    }

    // ---------------------------------------------------------------------
    // Astro
    // ---------------------------------------------------------------------

    /** Saves the Astro settings (clamped to what the lens can do, when known). */
    fun updateAstroConfig(config: AstroConfig) {
        val caps = _uiState.value.astroCapabilities
        val next = caps?.let { config.clampedTo(it).copy(saveRaw = config.saveRaw) } ?: config
        // Optimistic, so dials follow the finger without waiting for DataStore.
        _uiState.update { it.copy(userPreferences = it.userPreferences.copy(astro = next)) }
        viewModelScope.launch { userPreferencesRepository.updateAstroConfig(next) }
    }

    private fun startAstroSession() {
        val state = _uiState.value
        if (state.astroSession != null || state.isProcessing) return
        val caps = state.astroCapabilities
        if (caps == null) {
            showMessage(UiText.of(R.string.camera_not_ready))
            return
        }
        if (!caps.manualSensor) {
            showMessage(UiText.of(R.string.no_manual_exposure), durationMs = 4000)
            return
        }
        val config = state.userPreferences.astro.clampedTo(caps)
        releaseFocus()
        _uiState.update {
            it.copy(
                astroSession = AstroSessionState(
                    config,
                    startedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
                    extendedExposure = caps.isExtended(config.shutterNs),
                )
            )
        }
        captureEngine.playShutterSound()
        captureEngine.startAstro(config) { event -> onAstroEvent(event) }
    }

    /** Ends the session after the frames taken so far (the exposure in progress is dropped). */
    fun stopAstroSession() {
        val session = _uiState.value.astroSession ?: return
        if (session.phase == AstroPhase.STOPPING) return
        _uiState.update { it.copy(astroSession = it.astroSession?.copy(phase = AstroPhase.STOPPING)) }
        captureEngine.stopAstro()
    }

    private fun onAstroEvent(event: AstroEvent) {
        if (event is AstroEvent.Finished) {
            _uiState.update { it.copy(astroSession = null) }
            val n = event.framesSaved
            val frames = UiText.plural(R.plurals.astro_saved_in, n, n, event.folder.orEmpty())
            val error = event.error
            when {
                error != null && n > 0 -> showMessage(UiText.of(R.string.astro_stopped, errorText(error, R.string.astro_failed), frames), 6000)
                error != null -> showMessage(errorText(error, R.string.astro_failed), 5000)
                n > 0 -> showMessage(frames, 4000)
            }
            if (n > 0) viewModelScope.launch {
                delay(500.milliseconds)
                refreshThumbnail()
            }
            return
        }
        _uiState.update { state ->
            val s = state.astroSession ?: return@update state
            val next = state.copy(astroSession = s.after(event))
            if (event is AstroEvent.Saved) next.copy(lastCapturedUri = event.uri.toUri()) else next
        }
    }

    // ---------------------------------------------------------------------
    // Scan
    // ---------------------------------------------------------------------

    private var scanPreviewJob: Job? = null

    /**
     * Scan mode shutter: the photo stays in memory and opens the review. With a document found
     * for certain it goes straight to the flattened page; otherwise to the corner editor, with
     * the uncertain outline to check or a default one to drag into place.
     */
    private fun captureScan() {
        // The volume key still reaches here while the review is open: one scan at a time.
        if (_uiState.value.scanReview != null) return
        if (_uiState.value.scanShots == ScanShots.MULTI) return captureMultiShot()
        _uiState.update { it.copy(isProcessing = true, capturePipeline = CapturePipeline.SCAN) }
        val shutterSound = ShutterSound(captureEngine::playShutterSound)
        captureEngine.captureDocument(
            onTaken = shutterSound::onTaken,
            onCaptured = { photo, document ->
                shutterSound.onSuccess()
                _uiState.update { it.copy(isProcessing = false, capturePipeline = null) }
                reviewScan(photo, document?.corners, document?.certain == true)
            },
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Scan capture failed", error)
                _uiState.update { it.copy(isProcessing = false, capturePipeline = null) }
                showMessage(UiText.of(R.string.capture_failed))
            },
        )
    }

    /** Opens the review of [photo] with the outline found on it. */
    private fun reviewScan(photo: android.graphics.Bitmap, corners: FloatArray?, certain: Boolean, fromMultiShot: Boolean = false) {
        _uiState.update {
            it.copy(
                scanReview = ScanReview(
                    source = photo,
                    corners = corners ?: DocumentQuad.DEFAULT,
                    detectedCorners = corners,
                    filter = it.userPreferences.scanFilter,
                    step = if (certain) ScanStep.RESULT else ScanStep.ADJUST,
                    fromMultiShot = fromMultiShot,
                ),
            )
        }
        when {
            certain -> renderScanPreview()
            corners != null -> showMessage(UiText.of(R.string.scan_check_corners), 3500)
            else -> showMessage(UiText.of(R.string.scan_no_document), 3500)
        }
    }

    // Multi-shot: the photo of the page first, then close-ups matched to it. The shutter stays
    // busy until a close-up is placed, so the shots come in one at a time.

    /** What to do once the user agrees to discard the shots (a mode change); null = just discard. */
    private var afterDiscard: (() -> Unit)? = null

    fun setScanShots(shots: ScanShots) {
        val state = _uiState.value
        if (state.multiShot != null || state.isProcessing || state.timerCountdown != null) return
        if (shots == ScanShots.MULTI && multiShotScanner?.isSupported != true) {
            showMessage(UiText.of(R.string.scan_no_memory_multi))
            return
        }
        _uiState.update { it.copy(scanShots = shots) }
    }

    private fun captureMultiShot() {
        val scanner = multiShotScanner ?: return
        if (_uiState.value.multiShot?.session?.isFull == true) {
            showMessage(UiText.of(R.string.scan_full))
            return
        }
        _uiState.update { it.copy(isProcessing = true, capturePipeline = CapturePipeline.SCAN) }
        val shutterSound = ShutterSound(captureEngine::playShutterSound)
        captureEngine.captureDocument(
            onTaken = shutterSound::onTaken,
            onCaptured = { photo, document ->
                shutterSound.onSuccess()
                viewModelScope.launch {
                    val current = _uiState.value.multiShot
                    if (current != null) _uiState.update { it.copy(multiShot = current.copy(hint = UiText.of(R.string.scan_placing))) }
                    val next = withContext(Dispatchers.Default) {
                        if (current == null) startMultiShot(scanner, photo, document) else addCloseUp(scanner, current, photo)
                    }
                    // The first shot doesn't hold the mode: the user may have left Page Scan meanwhile.
                    val left = _uiState.value.currentMode != CameraMode.SCAN
                    if (next == null) showMessage(UiText.of(R.string.scan_no_memory))
                    _uiState.update { it.copy(isProcessing = false, capturePipeline = null, multiShot = next.takeUnless { left }) }
                }
            },
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Multi-shot capture failed", error)
                _uiState.update { it.copy(isProcessing = false, capturePipeline = null) }
                showMessage(UiText.of(if (_uiState.value.multiShot == null) R.string.capture_failed else R.string.capture_failed_shots_kept))
            },
        )
    }

    private fun startMultiShot(
        scanner: com.fearmikey.camera.data.engine.processing.MultiShotScanner,
        photo: android.graphics.Bitmap,
        document: com.fearmikey.camera.domain.model.DetectedDocument?,
    ): MultiShotUiState? {
        scanner.clear()
        val scale = MULTI_SHOT_THUMBNAIL_SIDE / maxOf(photo.width, photo.height)
        val thumbnail = try {
            photo.scale((photo.width * scale).toInt().coerceAtLeast(1), (photo.height * scale).toInt().coerceAtLeast(1))
        } catch (e: OutOfMemoryError) {
            android.util.Log.w("CameraViewModel", "No memory for a multi-shot scan", e)
            return null
        }
        return MultiShotUiState(
            session = MultiShotSession(photo), corners = document?.corners, certain = document?.certain == true,
            thumbnail = thumbnail, hint = UiText.of(R.string.scan_move_closer),
        )
    }

    /** The scan with [photo] added, or the same one with a hint about what was wrong with it. */
    private fun addCloseUp(
        scanner: com.fearmikey.camera.data.engine.processing.MultiShotScanner, current: MultiShotUiState, photo: android.graphics.Bitmap,
    ): MultiShotUiState {
        val match = scanner.match(current.session.page, photo)
        val verdict = match?.verdict ?: ShotVerdict.FAILED
        val kept = if (match != null && verdict == ShotVerdict.MATCHED) scanner.keep(photo) else null
        photo.recycle()
        if (match == null || verdict != ShotVerdict.MATCHED) return current.copy(hint = UiText.of(verdict.hintRes))
        if (kept == null) return current.copy(hint = UiText.of(ShotVerdict.FAILED.hintRes))
        return current.copy(session = current.session.offer(kept, match), hint = UiText.of(R.string.scan_added))
    }

    /** Takes back the last shot; the photo of the page is the last to go. */
    fun undoMultiShot() {
        val state = _uiState.value
        val current = state.multiShot ?: return
        if (state.isProcessing) return
        val last = current.session.closeUps.lastOrNull()
        val session = current.session.undo()
        if (session == null) return endMultiShot()
        last?.photo?.delete()
        _uiState.update { it.copy(multiShot = current.copy(session = session, hint = UiText.of(R.string.scan_removed))) }
    }

    /** Asks before the shots are thrown away; [then] runs once they are. */
    fun cancelMultiShot(then: (() -> Unit)? = null) {
        if (_uiState.value.isProcessing || _uiState.value.scanReview != null) return
        // A countdown would take a shot behind the question.
        cancelTimer()
        afterDiscard = then
        _uiState.update { it.copy(multiShot = it.multiShot?.copy(askDiscard = true)) }
    }

    fun answerDiscard(discard: Boolean) {
        val then = afterDiscard
        afterDiscard = null
        if (discard) {
            endMultiShot()
            then?.invoke()
        } else {
            _uiState.update { it.copy(multiShot = it.multiShot?.copy(askDiscard = false)) }
        }
    }

    private fun endMultiShot() {
        _uiState.update { it.copy(multiShot = null) }
        viewModelScope.launch(Dispatchers.IO) { if (_uiState.value.multiShot == null) multiShotScanner?.clear() }
    }

    /**
     * Merges the close-ups and opens the review. Without any, or when merging fails, the review
     * shows the photo of the page, like a single scan. The shots stay until the scan is saved.
     */
    fun finishMultiShot() {
        val state = _uiState.value
        val scan = state.multiShot ?: return
        val scanner = multiShotScanner ?: return
        if (state.isProcessing || state.scanReview != null) return
        cancelTimer()
        val session = scan.session
        if (session.closeUps.isEmpty()) return reviewScan(session.page, scan.corners, scan.certain, fromMultiShot = true)
        _uiState.update { it.copy(isProcessing = true, capturePipeline = CapturePipeline.SCAN, multiShot = scan.copy(merged = 0)) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                scanner.merge(session) { done -> _uiState.update { it.copy(multiShot = it.multiShot?.copy(merged = done)) } }
            }
            _uiState.update { it.copy(isProcessing = false, capturePipeline = null, multiShot = it.multiShot?.copy(merged = null)) }
            reviewScan(result?.picture ?: session.page, scan.corners, scan.certain, fromMultiShot = true)
            if (result == null) {
                showMessage(UiText.of(R.string.scan_merge_failed), 4500)
            } else if (result.used < session.closeUps.size) {
                showMessage(UiText.plural(R.plurals.scan_not_merged, session.closeUps.size, session.closeUps.size - result.used, session.closeUps.size), 4500)
            }
        }
    }

    /** Corner drag in the review (already checked to be a valid outline). */
    fun setScanCorners(corners: FloatArray) {
        _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(corners = corners)) }
    }

    /** Back to the detected outline, or the default one if nothing was detected. */
    fun resetScanCorners() {
        _uiState.update { s ->
            s.copy(scanReview = s.scanReview?.let { it.copy(corners = it.detectedCorners ?: DocumentQuad.DEFAULT) })
        }
    }

    fun setScanFilter(filter: ScanFilter) {
        val review = _uiState.value.scanReview ?: return
        if (review.filter == filter) return
        _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(filter = filter, preview = null)) }
        viewModelScope.launch { userPreferencesRepository.updateScanFilter(filter) }
        renderScanPreview()
    }

    /** From the page to the corner editor. */
    fun adjustScan() {
        scanPreviewJob?.cancel()
        _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(step = ScanStep.ADJUST)) }
    }

    /** From the corner editor to the flattened page. */
    fun finishScanAdjust() {
        _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(step = ScanStep.RESULT, preview = null)) }
        renderScanPreview()
    }

    /** Discards the photo (nothing was saved) and returns to the viewfinder; a multi-shot scan goes on there. */
    fun closeScan() {
        scanPreviewJob?.cancel()
        _uiState.update { it.copy(scanReview = null) }
    }

    /** Flattens at full resolution, saves, and returns to the viewfinder. */
    fun saveScan() {
        val review = _uiState.value.scanReview ?: return
        if (review.saving) return
        scanPreviewJob?.cancel()
        _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(saving = true)) }
        viewModelScope.launch {
            val page = withContext(Dispatchers.Default) {
                com.fearmikey.camera.data.engine.processing.DocumentScanner.render(review.source, review.corners, review.filter)
            }
            if (page == null) {
                _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(saving = false)) }
                showMessage(UiText.of(R.string.scan_process_failed))
                return@launch
            }
            captureEngine.saveDocument(
                page,
                onSuccess = { uri ->
                    page.recycle()
                    _uiState.update { it.copy(scanReview = null, lastCapturedUri = uri.toUri()) }
                    if (review.fromMultiShot) endMultiShot()
                    showMessage(UiText.of(R.string.scan_saved))
                    viewModelScope.launch {
                        delay(500.milliseconds)
                        refreshThumbnail()
                    }
                },
                onError = { error ->
                    page.recycle()
                    android.util.Log.e("CameraViewModel", "Saving the scan failed", error)
                    _uiState.update { s -> s.copy(scanReview = s.scanReview?.copy(saving = false)) }
                    showMessage(UiText.of(R.string.scan_save_failed))
                },
            )
        }
    }

    /** Renders the page at screen size for the current corners and look (the latest wins). */
    private fun renderScanPreview() {
        scanPreviewJob?.cancel()
        val review = _uiState.value.scanReview ?: return
        scanPreviewJob = viewModelScope.launch {
            val page = withContext(Dispatchers.Default) {
                com.fearmikey.camera.data.engine.processing.DocumentScanner.render(
                    review.source, review.corners, review.filter, maxPixels = SCAN_PREVIEW_PIXELS,
                )
            }
            _uiState.update { s ->
                val current = s.scanReview
                // Still the same photo, outline and look: show it.
                if (page != null && current != null && current.source === review.source &&
                    current.corners === review.corners && current.filter == review.filter
                ) s.copy(scanReview = current.copy(preview = page)) else s
            }
            if (page == null && _uiState.value.scanReview?.source === review.source) showMessage(UiText.of(R.string.scan_process_failed))
        }
    }

    private fun handlePanoramaCapture() {
        if (_uiState.value.isPanoramaCapturing) {
            stopPanoramaCapture()
            return
        }
        if (panoramaStitching) {
            showMessage(UiText.of(R.string.panorama_still_stitching))
            return
        }
        _uiState.update { it.copy(isPanoramaCapturing = true) }
        _panoramaProgress.value = null
        captureEngine.playStartRecordingSound()
        captureEngine.startPanorama(
            onSuccess = {},
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Panorama start failed", error)
                _uiState.update { it.copy(isPanoramaCapturing = false) }
                _panoramaProgress.value = null
                showMessage(UiText.of(R.string.panorama_unavailable))
            }
        )
    }

    private fun stopPanoramaCapture() {
        if (!_uiState.value.isPanoramaCapturing) return
        panoramaStitching = true
        captureEngine.playStopRecordingSound()
        _uiState.update {
            it.copy(isPanoramaCapturing = false, backgroundTaskMessage = StatusMessage(UiText.of(R.string.panorama_stitching), busy = true))
        }
        _panoramaProgress.value = null
        captureEngine.stopPanorama(
            onSuccess = { uriString ->
                panoramaStitching = false
                _uiState.update { it.copy(lastCapturedUri = uriString.toUri()) }
                setPanoramaMessage(UiText.of(R.string.panorama_saved), 2500)
                viewModelScope.launch {
                    delay(500.milliseconds)
                    refreshThumbnail()
                }
            },
            onError = { error ->
                panoramaStitching = false
                android.util.Log.e("CameraViewModel", "Panorama failed", error)
                val tooShort = (error as? CaptureProblemException)?.problem == CaptureProblem.PANORAMA_TOO_SHORT
                val text = UiText.of(if (tooShort) CaptureProblem.PANORAMA_TOO_SHORT.messageRes else R.string.panorama_failed)
                setPanoramaMessage(text, 3000)
            }
        )
    }

    private fun setPanoramaMessage(text: UiText, durationMs: Long) {
        panoramaMessageJob?.cancel()
        val message = StatusMessage(text)
        _uiState.update { it.copy(backgroundTaskMessage = message) }
        panoramaMessageJob = viewModelScope.launch {
            delay(durationMs)
            if (_uiState.value.backgroundTaskMessage == message) {
                _uiState.update { it.copy(backgroundTaskMessage = null) }
            }
        }
    }

    fun toggleCapture() {
        val state = _uiState.value
        if (CameraModes.isVideo(state.currentMode)) {
            if (state.isRecording) {
                stopVideo()
            } else {
                startVideo()
            }
        } else if (state.isHoldStillCapture) {
            // The shutter is a stop button during a Night capture.
            finishCaptureEarly()
        } else {
            takePicture()
        }
    }

    /** Stop button of a Night capture: end the burst now and merge the frames it has. */
    private fun finishCaptureEarly() {
        if (!_uiState.value.canFinishCaptureEarly) return
        // Shown as processing at once; the engine may still take a frame or two first.
        _uiState.update { it.copy(captureStage = CaptureStage(CapturePhase.PROCESSING)) }
        captureEngine.finishCaptureEarly()
    }

    fun startVideo() {
        _uiState.update { it.copy(isRecording = true, isPaused = false, recordingDuration = "00:00") }
        stopRecordingTimer()
        captureEngine.playStartRecordingSound()
        captureEngine.startSlowMoVideo(
            onSuccess = {
                // The timer counts recorded time: Slow motion and Time lapse first have to open
                // the camera (a second or so), so it starts when frames really reach the file.
                val state = _uiState.value
                if (state.isRecording && !state.isPaused) startRecordingTimer()
            },
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Recording failed", error)
                stopRecordingTimer()
                _uiState.update { it.copy(isRecording = false, isPaused = false) }
                endQuickTake()
                showMessage(errorText(error, R.string.recording_failed))
            }
        )
    }

    fun stopVideo() {
        stopRecordingTimer()
        // Update UI immediately; the URI arrives once the file is finalized.
        _uiState.update { it.copy(isRecording = false, isPaused = false) }
        if (quickTakePending) {
            // Released (or paused) while the camera was still switching to video: nothing recorded.
            endQuickTake()
            return
        }
        captureEngine.stopSlowMoVideo(
            onSuccess = { uriString ->
                _uiState.update { it.copy(lastCapturedUri = uriString.toUri()) }
                endQuickTake()
            },
            onError = { error ->
                android.util.Log.e("CameraViewModel", "Stopping the recording failed", error)
                endQuickTake()
                showMessage(errorText(error, R.string.recording_failed))
            },
        )
        // After stopping, so the chime can't end up in the clip.
        captureEngine.playStopRecordingSound()
    }

    private fun endQuickTake() {
        if (!quickTakeActive && !quickTakePending) return
        quickTakeActive = false
        quickTakePending = false
        quickTakeReturnMode?.let { captureEngine.setMode(it) }
        quickTakeReturnMode = null
    }

    fun pauseVideo() {
        if (_uiState.value.isRecording && !_uiState.value.isPaused) {
            _uiState.update { it.copy(isPaused = true) }
            captureEngine.pauseVideo()
            pauseRecordingTimer()
        }
    }

    fun resumeVideo() {
        if (_uiState.value.isRecording && _uiState.value.isPaused) {
            _uiState.update { it.copy(isPaused = false) }
            captureEngine.resumeVideo()
            startRecordingTimer()
        }
    }

    fun takePhotoDuringVideo() {
        if (!_uiState.value.modeCaps.supportsVideoSnapshot) return
        val shutterSound = ShutterSound(captureEngine::playShutterSound)
        captureEngine.captureVideoSnapshot(
            onTaken = shutterSound::onTaken,
            onSuccess = { uriString ->
                shutterSound.onSuccess()
                _uiState.update { it.copy(lastCapturedUri = uriString.toUri()) }
            },
            onError = { showMessage(UiText.of(R.string.snapshot_unavailable)) },
        )
    }

    private fun startRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (true) {
                delay(1000)
                secondsRecorded++
                val minutes = secondsRecorded / 60
                val seconds = secondsRecorded % 60
                val duration = String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
                _uiState.update { it.copy(recordingDuration = duration) }
            }
        }
    }

    private fun pauseRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = null
    }

    private fun stopRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        secondsRecorded = 0
    }

    /** The app was left during the burst: CameraX reports the last photo as failed then, although it is saved. */
    private var burstLeft = false

    /** The shutter was slid to the left: photos until [burstStop] (the self-timer doesn't apply). */
    fun burstStart() {
        val state = _uiState.value
        if (state.isRecording || state.isProcessing || timerJob != null || !state.modeCaps.supportsBurst) return
        burstHeld = true
        afterFocusLight(::burstNow)
    }

    /** The finger is still on the shutter. */
    private var burstHeld = false

    private fun burstNow() {
        if (_uiState.value.isProcessing) return
        burstLeft = false
        _uiState.update { it.copy(isProcessing = true, burstCount = 0) }
        captureEngine.startBurst(
            onTaken = { count ->
                captureEngine.playShutterSound()
                _uiState.update { it.copy(burstCount = count) }
            },
            onEnd = { lastUri, saved, failed ->
                _uiState.update {
                    it.copy(isProcessing = false, burstCount = null, lastCapturedUri = lastUri?.toUri() ?: it.lastCapturedUri)
                }
                when {
                    burstLeft -> Unit
                    saved == 0 -> showMessage(UiText.of(R.string.burst_failed))
                    failed > 0 -> showMessage(UiText.plural(R.plurals.burst_partly_saved, saved, saved, failed))
                }
                viewModelScope.launch {
                    delay(500.milliseconds)
                    refreshThumbnail()
                }
            },
        )
        // Let go while the burst was waiting to begin: just the first photo.
        if (!burstHeld) captureEngine.stopBurst()
    }

    fun burstStop() {
        burstHeld = false
        captureEngine.stopBurst()
    }

    fun quickTakeStart() {
        val state = _uiState.value
        if (state.isRecording || state.isProcessing || timerJob != null || !state.modeCaps.supportsQuickTake) return
        when (state.currentMode) {
            CameraMode.VIDEO -> startVideo()
            CameraMode.PHOTO, CameraMode.PORTRAIT -> {
                // Temporarily switch the engine to video; recording starts in onCameraReady().
                // Show the recording state right away so the hold feels instant while the
                // session reconfigures (the timer starts with the actual recording).
                quickTakeReturnMode = state.currentMode
                quickTakePending = true
                _uiState.update { it.copy(isRecording = true, isPaused = false, recordingDuration = "00:00") }
                captureEngine.setMode(CameraMode.VIDEO)
            }
            else -> Unit
        }
    }

    fun quickTakeStop() {
        // stopVideo() also handles a release before the camera was ready (quickTakePending).
        if (_uiState.value.isRecording) stopVideo()
    }

    private fun setupGestureTrigger() {
        captureEngine.setOnGestureListener { result ->
            viewModelScope.launch {
                // Raw boxes: the HUD's trackers smooth, predict and fade them per display frame
                // (a missing hand holds briefly, then fades), so nothing is smoothed or delayed here.
                _gestureState.update {
                    it.copy(
                        handBox = result.handBoundingBox,
                        faceBox = result.faceBoundingBox,
                        frameWidth = result.frameWidth,
                        frameHeight = result.frameHeight,
                        timeNs = result.timeNs,
                        analyzing = true,
                    )
                }
                if (result.handBoundingBox != null) {
                    // Trigger timer with a 1s delay. Only the overlay depends on the boxes: a
                    // trigger that already fired still starts the timer once the hand is lowered.
                    val state = _uiState.value
                    if (result.isTriggered && timerJob == null && gestureTriggerJob == null &&
                        !state.isRecording && !state.isProcessing && state.modeCaps.supportsTimer &&
                        state.captureType == CaptureType.PHOTO) {

                        // Tried out with the explaining sheet still up: it makes way for the countdown.
                        if (state.showsPalmTimerIntro) dismissPalmTimerIntro()
                        gestureTriggerJob = viewModelScope.launch {
                            _gestureState.update { it.copy(isTimerPending = true) }
                            delay(1000) // 1s lock-on delay
                            _gestureState.update { it.copy(isTimerPending = false) }
                            startTimer(3)
                            gestureTriggerJob = null
                        }
                    }
                }
            }
        }
    }

    /** Sweep progress comes from image tracking in the native engine (no sensor dots). */
    private fun setupPanoramaListener() {
        captureEngine.setOnPanoramaProgressListener { progress ->
            val state = _uiState.value
            if (state.currentMode != CameraMode.PANORAMA) return@setOnPanoramaProgressListener
            // Idle thumbnails only before a sweep, sweep progress only during one.
            if (progress.isIdlePreview == state.isPanoramaCapturing) return@setOnPanoramaProgressListener
            _panoramaProgress.value = progress
            if (!progress.isIdlePreview && progress.hint == PanoramaHint.COMPLETE) stopPanoramaCapture()
        }
    }

    /**
     * Pinch: immediate, or lightly smoothed while a video records ([ZoomMotion.follow]). Takes
     * over from a running preset glide.
     */
    fun setZoom(ratio: Float) {
        // Zooming mid-sweep would break panorama tracking.
        if (_uiState.value.isPanoramaCapturing) return
        if (recordsLiveZoom()) {
            moveRecordingZoom { motion ->
                motion.follow(clampZoom(ratio))
                _zoomState.update { it.copy(target = null) }
            }
            return
        }
        if (zoomJob != null || recordingZoom.read { true } == true) {
            cancelZoomMove()
            _zoomState.update { it.copy(target = null) }
        }
        applyZoom(ratio)
    }

    /**
     * What the next pinch step multiplies: the live zoom, or where the fingers already are while
     * the smoothed zoom of a recording is still catching up with them.
     */
    val pinchZoomBase: Float
        get() = recordingZoom.read { if (it.glide == null) it.targetRatio else it.ratio } ?: _zoomState.value.level

    /** The running preset glide outside a recording. */
    private var zoomJob: Job? = null

    /** Moves the zoom while a video records. The zoom row's value follows ten times a second. */
    private val recordingZoom = RecordingZoom(
        setZoom = captureEngine::setZoom,
        show = { ratio -> _zoomState.update { it.copy(level = ratio) } },
        onMove = { moving ->
            captureEngine.setZoomMoving(moving)
            if (!moving) _zoomState.update { it.copy(target = null) }
        },
    )

    /** The zoom right now ([ZoomUiState.level] lags a little behind it during a [recordingZoom] move). */
    private fun liveZoom(): Float = recordingZoom.read { it.ratio } ?: _zoomState.value.level

    private fun cancelZoomMove() {
        zoomJob?.cancel()
        zoomJob = null
        recordingZoom.stop()
    }

    /** Zoom moves end up in a video right now (not paused, and not fixed for the recording). */
    private fun recordsLiveZoom(): Boolean = _uiState.value.let {
        it.isRecording && !it.isPaused && it.modeCaps.supportsZoomWhileRecording
    }

    /**
     * A tap on a zoom preset. While recording, a second tap on the preset the zoom is still
     * gliding to gets there quickly.
     */
    fun selectZoomPreset(ratio: Float) {
        val again = recordingZoom.read {
            it.glide != null && ZoomMotion.doublings(it.targetRatio, clampZoom(ratio)) < 0.01
        } == true
        val glide = if (again) ZoomMotion.Glide.QUICK else ZoomMotion.Glide.CINEMATIC
        if (recordsLiveZoom()) {
            android.util.Log.i(ZOOM_TAG, "Preset ${ratio}x tapped while recording: $glide glide from ${liveZoom()}x")
        }
        animateZoomTo(ratio, glide)
    }

    /** Gives the recording's zoom a new target; [steer] runs with the motion locked. */
    private fun moveRecordingZoom(steer: (ZoomMotion) -> Unit) {
        zoomJob?.cancel()
        zoomJob = null
        val policy = zoomPolicy()
        recordingZoom.steer(_zoomState.value.level, policy.min, policy.max, steer)
    }

    /** Material standard easing (same curve as Compose's FastOutSlowInEasing). */
    private val zoomEasing = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)

    /**
     * Glides the zoom to [ratio] (zoom presets, volume keys), one step per display frame.
     * Interpolated in log space so every doubling takes equal time (0.5x -> 1x feels like
     * 1x -> 2x); the duration grows with the distance (about 200 ms + 90 ms per doubling,
     * capped at 420 ms). On multi-lens phones the camera HAL switches lenses mid-glide, which
     * reads as one continuous move instead of a cut. While a video records the slower, even
     * [ZoomMotion] glide [recordingGlide] is used instead.
     */
    fun animateZoomTo(ratio: Float, recordingGlide: ZoomMotion.Glide = ZoomMotion.Glide.CINEMATIC) {
        if (_uiState.value.isPanoramaCapturing) return
        val target = clampZoom(ratio)
        val start = liveZoom()
        if (recordsLiveZoom() && start > 0f) {
            if (zoomJob == null && recordingZoom.read { true } == null && abs(target - start) < 0.001f) return
            moveRecordingZoom { motion ->
                motion.glideTo(target, recordingGlide)
                _zoomState.update { it.copy(target = target) }
            }
            return
        }
        cancelZoomMove()
        if (abs(target - start) < 0.001f || start <= 0f) {
            _zoomState.update { it.copy(target = null) }
            applyZoom(target)
            return
        }
        val doublings = abs(ln(target / start)) / ln(2f)
        val durationMs = (200f + 90f * doublings).coerceAtMost(420f)
        _zoomState.update { it.copy(target = target) }
        zoomJob = viewModelScope.launch {
            val choreographer = android.view.Choreographer.getInstance()
            val startNanos = awaitFrame(choreographer)
            var now = startNanos
            while (true) {
                val t = ((now - startNanos) / 1_000_000f / durationMs).coerceIn(0f, 1f)
                applyZoom(start * (target / start).pow(zoomEasing.getInterpolation(t)))
                if (t >= 1f) break
                now = awaitFrame(choreographer)
            }
            applyZoom(target)
            _zoomState.update { it.copy(target = null) }
            zoomJob = null
        }
    }

    /** Suspends until the next display frame (vsync-aligned steps; viewModelScope is Main). */
    private suspend fun awaitFrame(choreographer: android.view.Choreographer): Long =
        suspendCancellableCoroutine { cont ->
            val callback = android.view.Choreographer.FrameCallback { nanos -> cont.resume(nanos) }
            choreographer.postFrameCallback(callback)
            cont.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
        }

    private fun clampZoom(ratio: Float): Float = zoomPolicy().clamp(ratio)

    private fun applyZoom(ratio: Float) {
        val clampedRatio = clampZoom(ratio)
        if (abs(clampedRatio - _zoomState.value.level) > 0.001f) {
            _zoomState.update { it.copy(level = clampedRatio) }
            captureEngine.setZoom(clampedRatio)
        }
    }

    fun refreshThumbnail() {
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching { mediaRepository.getLatestMediaUri() }.getOrNull()
            }
            _uiState.update { it.copy(lastCapturedUri = uri) }
        }
    }

    fun toggleProMode() {
        val state = _uiState.value
        if (!state.isProMode && !state.modeCaps.offersAdjustments) {
            // In Photo the only path that ignores them is HDR.
            showMessage(
                if (state.currentMode == CameraMode.PHOTO) UiText.of(R.string.manual_controls_turn_off_hdr)
                else UiText.of(R.string.manual_controls_not_in_mode, UiText.of(state.currentMode.labelRes))
            )
            return
        }
        setProModeEnabled(!state.isProMode)
    }

    private fun setProModeEnabled(enabled: Boolean) {
        _uiState.update { it.copy(isProMode = enabled) }
        syncEngineProMode()
    }

    /**
     * The engine applies the manual config only while the adjustments row is open in a mode
     * whose capture path honors it (ModeCapabilities.supportsManualControls); in Slow motion /
     * Time lapse the row only offers exposure compensation and speed.
     */
    private fun syncEngineProMode() {
        val state = _uiState.value
        val engineOn = state.isProMode && state.modeCaps.supportsManualControls
        if (engineOn) captureEngine.updateManualConfig(state.proConfig)
        captureEngine.setProMode(engineOn)
    }

    fun updateProConfig(config: ProConfig) {
        _uiState.update { it.copy(proConfig = config) }
        captureEngine.updateManualConfig(config)
    }

    /**
     * The full-size ring and its brightness slider stay for a few seconds (restarted while the
     * slider is used); then the ring shrinks to a marker for as long as the hold lasts.
     */
    private fun scheduleFocusDismiss() {
        focusJob?.cancel()
        focusJob = viewModelScope.launch {
            delay(FOCUS_RING_MS)
            _focusState.update { it?.copy(isExpanded = false) }
            // Still no answer from the camera (CameraX gives up a scan after 5 s): nothing is held.
            delay(FOCUS_SCAN_TIMEOUT_MS - FOCUS_RING_MS)
            if (_focusState.value?.status == FocusStatus.SCANNING) releaseFocus()
        }
    }

    /** Visible viewfinder width / height (photos are cropped to what it shows). */
    fun onViewfinderAspect(widthOverHeight: Float) {
        captureEngine.setViewfinderAspectRatio(widthOverHeight)
    }

    /**
     * Tap on the viewfinder (normalized position): focus and meter there, and hold both until
     * the camera turns away (releaseFocusIfMoved), another tap, or a mode/camera switch.
     */
    fun focusAt(x: Float, y: Float) {
        // On the ring of a long-press lock a tap brings the brightness slider back; the lock stays.
        val held = _focusState.value
        if (held != null && held.isPinned && FocusPolicy.isOnRing(x, y, held.point.x, held.point.y)) {
            _focusState.value = held.copy(isExpanded = true)
            scheduleFocusDismiss()
            return
        }
        startFocus(x, y, pin = false)
    }

    /**
     * Long-press on the viewfinder: AE/AF lock. Focus and exposure stay as they are on that
     * spot while the picture is recomposed ([FocusState.isPinned]), until [releaseFocus],
     * another tap or a mode/camera switch.
     */
    fun lockFocusAt(x: Float, y: Float) = startFocus(x, y, pin = true)

    private fun startFocus(x: Float, y: Float, pin: Boolean) {
        val state = _uiState.value
        // While a Camera2 capture or recording has the camera, the viewfinder can't focus.
        val camera2Busy = (state.isProcessing && state.capturePipeline?.usesCamera2 == true) ||
            state.isCamera2Recording
        if (camera2Busy || shutterWaits) return

        val request = ++focusSeq
        _focusState.value = FocusState(androidx.compose.ui.geometry.Offset(x, y), isPinned = pin)
        // A tap's hold ends when the camera turns away from this direction (see onSensorChanged).
        focusAnchor = if (!pin && hasLookDir) lookDir.copyOf() else null
        // A new tap starts from neutral brightness, as on most camera apps.
        if (state.exposureIndex != 0) {
            _uiState.update { it.copy(exposureIndex = 0) }
            captureEngine.setExposureCompensation(0)
        }

        // Not into a photo that is being taken or about to be, and not where the lens or the exposure is
        // set by hand: then nothing focuses, or the viewfinder doesn't say how dark it is.
        val manual = state.isProMode && (state.proConfig.hasManualExposure || state.proConfig.focusDistance != null)
        val light = state.modeCaps.focusLight && timerJob == null && !state.isProcessing && !state.isRecording && !manual
        captureEngine.focusAt(x, y, lock = pin, light = light) { focused ->
            if (request != focusSeq) return@focusAt
            if (focused) {
                _focusState.update { it?.copy(status = FocusStatus.FOCUSED) }
            } else {
                // The engine still meters the spot but the lens is back on continuous autofocus:
                // an ordinary hold (dropped by turning away), not a lock.
                if (pin && hasLookDir) focusAnchor = lookDir.copyOf()
                _focusState.update { it?.copy(status = FocusStatus.FAILED, isPinned = false) }
            }
        }
        scheduleFocusDismiss()
    }

    /** Ends a tap's hold or a long-press lock: continuous autofocus and normal metering again. */
    fun releaseFocus() {
        if (_focusState.value == null && focusAnchor == null) return
        focusSeq++
        focusJob?.cancel()
        focusAnchor = null
        _focusState.value = null
        captureEngine.cancelFocus()
    }

    fun initSensors(sensorManager: SensorManager) {
        this.sensorManager = sensorManager
        // Try Game Rotation Vector (No Magnetometer = No Drift/Twitching near metal)
        this.rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        
        if (this.rotationSensor == null) {
            // Fallback to absolute Rotation Vector
            this.rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        }
        
        // Fallback to accelerometer if rotation vector is not available
        if (this.rotationSensor == null) {
            this.rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        // Listener is registered in onResume() and removed in onPause().
    }

    private fun startLeveler() {
        rotationSensor?.let {
            // GAME rate (~50 Hz) keeps the bubble of the top-down leveler fluid.
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun stopLeveler() {
        // We only stop if we're not using orientation for icons either
        // But for this requirement, we want it always
        // sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        val type = event.sensor.type
        val ux: Float
        val uy: Float
        val uz: Float
        val smoothing: Float
        when (type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                // Device->world matrix: its third row is world "up" in device axes, its third
                // column the screen normal (opposite the camera) in world axes.
                ux = rotationMatrix[6]; uy = rotationMatrix[7]; uz = rotationMatrix[8]
                lookDir[0] = rotationMatrix[2]; lookDir[1] = rotationMatrix[5]; lookDir[2] = rotationMatrix[8]
                hasLookDir = true
                updateCaptureMotion()
                smoothing = 0.25f
            }
            Sensor.TYPE_ACCELEROMETER -> {
                // At rest the accelerometer reads +g along "up".
                ux = event.values[0]; uy = event.values[1]; uz = event.values[2]
                smoothing = 0.12f
            }
            else -> return
        }
        if (hasUp) {
            smoothUp[0] += smoothing * (ux - smoothUp[0])
            smoothUp[1] += smoothing * (uy - smoothUp[1])
            smoothUp[2] += smoothing * (uz - smoothUp[2])
        } else {
            smoothUp[0] = ux; smoothUp[1] = uy; smoothUp[2] = uz
            hasUp = true
        }
        val norm = sqrt(smoothUp[0] * smoothUp[0] + smoothUp[1] * smoothUp[1] + smoothUp[2] * smoothUp[2])
        if (norm < 1e-3f) return
        val x = smoothUp[0] / norm
        val y = smoothUp[1] / norm
        val z = smoothUp[2] / norm
        if (type == Sensor.TYPE_ACCELEROMETER) {
            // Without a gyro, panning is invisible; tilting still releases a focus lock.
            lookDir[0] = x; lookDir[1] = y; lookDir[2] = z
            hasLookDir = true
        }
        releaseFocusIfMoved()

        // Roll in the screen plane: + when the phone is turned clockwise.
        val roll = Math.toDegrees(atan2(-x, y).toDouble()).toFloat()
        // Elevation of the screen normal: +90 = lying flat with the camera facing down.
        val screenUp = degreesAsin(z)
        // Roll is meaningless near flat, so the orientation keeps its last value there.
        val upright = abs(screenUp) < FLAT_ANGLE_DEG
        if (upright) updateOrientation(roll)

        val facingDown = updateFacingDown(tiltFromDown = 90f - screenUp, timestampNs = event.timestamp)
        val orientation = _orientationState.value
        _levelState.value = LevelState(
            roll = roll,
            isLandscape = upright && !facingDown && (orientation == 90 || orientation == 270),
            isFacingDown = facingDown,
            downTiltX = degreesAsin(x),
            downTiltY = degreesAsin(y),
        )
    }

    private fun degreesAsin(v: Float): Float = Math.toDegrees(asin(v.coerceIn(-1f, 1f).toDouble())).toFloat()

    /**
     * Motion reticle of a hold-still capture: how far the camera direction has moved from where
     * it pointed when the capture began, along the device's x and y axes at that moment.
     * [rotationMatrix] must be current (rotation-vector sensors only).
     */
    private fun updateCaptureMotion() {
        // Moving while the camera still meters costs nothing: the aim is set by the first frames.
        val state = _uiState.value
        if (!state.isHoldStillCapture || state.captureStage?.phase != CapturePhase.EXPOSING) {
            if (motionAnchor != null) {
                motionAnchor = null
                _captureMotion.value = androidx.compose.ui.geometry.Offset.Zero
            }
            return
        }
        val anchor = motionAnchor ?: rotationMatrix.copyOf().also { motionAnchor = it }
        // Columns of the matrix are the device axes in world coordinates; the third one is the
        // screen normal, which points away from where the camera looks.
        val dx = rotationMatrix[2] - anchor[2]
        val dy = rotationMatrix[5] - anchor[5]
        val dz = rotationMatrix[8] - anchor[8]
        val alongX = dx * anchor[0] + dy * anchor[3] + dz * anchor[6]
        val alongY = dx * anchor[1] + dy * anchor[4] + dz * anchor[7]
        // Camera turned right = normal moved toward -x; tilted down = normal moved toward +y.
        val zoom = _zoomState.value.level
        _captureMotion.value = androidx.compose.ui.geometry.Offset(-degreesAsin(alongX) * zoom, degreesAsin(alongY) * zoom)
    }

    /** Icon/UI orientation with hysteresis so it doesn't flicker around 45 degrees. */
    private fun updateOrientation(roll: Float) {
        val current = _orientationState.value
        val currentRoll = when (current) {
            270 -> 90f
            90 -> -90f
            180 -> 180f
            else -> 0f
        }
        var delta = roll - currentRoll
        if (delta > 180f) delta -= 360f else if (delta < -180f) delta += 360f
        if (abs(delta) < ORIENTATION_HYSTERESIS_DEG) return
        _orientationState.value = when {
            roll > -45 && roll <= 45 -> 0
            roll > 45 && roll <= 135 -> 270
            roll > -135 && roll <= -45 -> 90
            else -> 180
        }
    }

    /**
     * The top-down leveler appears once the camera has pointed within [FACE_DOWN_ENTER_DEG] of
     * straight down for [FACE_DOWN_DELAY_NS], and hides past [FACE_DOWN_EXIT_DEG].
     */
    private fun updateFacingDown(tiltFromDown: Float, timestampNs: Long): Boolean {
        if (_levelState.value.isFacingDown) {
            if (tiltFromDown < FACE_DOWN_EXIT_DEG) return true
            faceDownSinceNs = 0L
            return false
        }
        if (tiltFromDown >= FACE_DOWN_ENTER_DEG) {
            faceDownSinceNs = 0L
            return false
        }
        if (faceDownSinceNs == 0L) faceDownSinceNs = timestampNs
        return timestampNs - faceDownSinceNs >= FACE_DOWN_DELAY_NS
    }

    /**
     * Moving the camera away from a tap-focused subject returns to continuous AF (as on Pixel).
     * How far that is shrinks with zoom (FocusPolicy); a long-press lock has no anchor and stays.
     */
    private fun releaseFocusIfMoved() {
        val anchor = focusAnchor ?: return
        if (FocusPolicy.hasTurnedAway(anchor, lookDir, _zoomState.value.level)) releaseFocus()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onCleared() {
        super.onCleared()
        sensorManager?.unregisterListener(this)
        recordingZoom.close()
    }

    private companion object {
        /** Scan review previews: screen-sized, fast to flatten. */
        const val SCAN_PREVIEW_PIXELS = 2_500_000L
        /** Longer side of the multi-shot coverage map's picture, pixels. */
        const val MULTI_SHOT_THUMBNAIL_SIDE = 480f
        /** Beyond this elevation the phone counts as pointing up/down: no horizon or orientation change. */
        const val FLAT_ANGLE_DEG = 60f
        /** Roll must pass 45 + 10 degrees before the UI orientation flips. */
        const val ORIENTATION_HYSTERESIS_DEG = 55f
        const val FACE_DOWN_ENTER_DEG = 20f
        const val FACE_DOWN_EXIT_DEG = 30f
        const val FACE_DOWN_DELAY_NS = 1_000_000_000L
        /** How long the full-size focus ring and its brightness slider stay after the last touch. */
        const val FOCUS_RING_MS = 4000L
        /** A scan with no result after this long is given up (CameraX times out at 5 s). */
        const val FOCUS_SCAN_TIMEOUT_MS = 6000L
        /** Zoom moves of a recording (CameraXProvider logs a summary of each under the same tag). */
        const val ZOOM_TAG = "RecordingZoom"
    }
}
