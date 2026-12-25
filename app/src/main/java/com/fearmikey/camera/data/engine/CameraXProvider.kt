package com.fearmikey.camera.data.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.location.Location
import android.media.MediaActionSound
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.data.engine.analysis.CodeScanAnalyzer
import com.fearmikey.camera.data.engine.analysis.CodeScanFrame
import com.fearmikey.camera.data.engine.analysis.DocumentAnalyzer
import com.fearmikey.camera.data.engine.analysis.DocumentFrame
import com.fearmikey.camera.data.engine.analysis.FrameAnalysisRouter
import com.fearmikey.camera.data.engine.analysis.PortraitFaceAnalyzer
import com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame
import com.fearmikey.camera.data.engine.gesture.GestureAnalyzer
import com.fearmikey.camera.data.engine.gesture.GestureResult
import com.fearmikey.camera.data.engine.processing.DocumentScanner
import com.fearmikey.camera.data.engine.processing.ImageProcessor
import com.fearmikey.camera.data.engine.processing.ImageTags
import com.fearmikey.camera.data.engine.processing.PortraitNetworks
import com.fearmikey.camera.data.engine.processing.PanoramaFrameAnalyzer
import com.fearmikey.camera.data.engine.processing.PanoramaSession
import com.fearmikey.camera.data.engine.processing.PanoramaTooShortException
import com.fearmikey.camera.data.engine.processing.PortraitSegmenter
import com.fearmikey.camera.data.engine.processing.ZoomBurstMerger
import com.fearmikey.camera.data.engine.processing.ZoomEnhancer
import com.fearmikey.camera.data.engine.processing.readAssetDirect
import com.fearmikey.camera.data.repository.MediaSaver
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.data.repository.UnderwaterPhoto
import com.fearmikey.camera.domain.model.DynamicDepth
import com.fearmikey.camera.domain.model.ExtendedZoom
import com.fearmikey.camera.domain.model.FeatureLevel
import com.fearmikey.camera.domain.model.FlashMode
import com.fearmikey.camera.domain.model.FrameGeometry
import com.fearmikey.camera.domain.model.PanoramaProgress
import com.fearmikey.camera.domain.model.PhotoColor
import com.fearmikey.camera.domain.model.PortraitAperture
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.ResolutionMode
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.VideoStabilizationPolicy
import com.fearmikey.camera.domain.model.VideoStreamPolicy
import com.fearmikey.camera.domain.model.VideoEncodingPolicy
import com.fearmikey.camera.domain.model.CameraModes
import com.fearmikey.camera.domain.model.LatestOnlyQueue
import com.fearmikey.camera.domain.model.LowLightFps
import com.fearmikey.camera.domain.model.NightExposure
import com.fearmikey.camera.domain.model.NightFocus
import com.fearmikey.camera.domain.model.NightViewfinder
import com.fearmikey.camera.domain.model.ViewfinderExposure
import com.fearmikey.camera.domain.model.LensStops
import com.fearmikey.camera.domain.model.ZoomBurst
import com.fearmikey.camera.domain.model.ZoomEnhance
import com.fearmikey.camera.domain.model.ZoomEnhancePlan
import com.fearmikey.camera.domain.model.ZoomTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import com.fearmikey.camera.domain.model.AspectRatio as DomainAspectRatio
import com.fearmikey.camera.data.engine.stabilizer.GyroSource
import com.fearmikey.camera.data.engine.stabilizer.ClipDataRecorder
import com.fearmikey.camera.data.engine.stabilizer.GyroDelays
import com.fearmikey.camera.data.engine.stabilizer.AppStabilizerCheck
import com.fearmikey.camera.data.engine.stabilizer.AppStabilizerEffect
import com.fearmikey.camera.data.engine.stabilizer.AppStabilizerProcessor
import com.fearmikey.camera.domain.stabilizer.AppStabilizerBudget
import com.fearmikey.camera.domain.stabilizer.AppStabilizerPolicy

class CameraXProvider(
    private val context: Context,
    private val processor: ImageProcessor,
    private val mediaSaver: MediaSaver,
    private val locationProvider: () -> Location?,
) : CaptureEngine {

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    /** Main thread writes; the camera and zoom threads only check for null. */
    @Volatile private var activeRecording: Recording? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var gestureAnalyzer: GestureAnalyzer? = null
    /** The bound Portrait viewfinder analyzer (it owns threads: close it when replaced). */
    private var portraitAnalyzer: PortraitFaceAnalyzer? = null
    private var gestureTriggerEnabled: Boolean = false
    private var gestureListener: ((GestureResult) -> Unit)? = null
    private var sensorFacesListener: ((com.fearmikey.camera.data.engine.analysis.SensorFaces) -> Unit)? = null
    /** The camera's own face detection for the viewfinder's face boxes (request option + results). */
    private val sensorFaces = SensorFaceDetection(context)
    private var panoramaProgressListener: ((PanoramaProgress) -> Unit)? = null
    private var cameraReadyListener: (() -> Unit)? = null
    private var lowLightListener: ((Boolean) -> Unit)? = null
    private var codeScanListener: ((CodeScanFrame) -> Unit)? = null
    private var portraitFacesListener: ((PortraitFaceFrame) -> Unit)? = null
    private var documentListener: ((DocumentFrame) -> Unit)? = null
    private var captureHandedOffListener: (() -> Unit)? = null
    private var focusReleasedListener: (() -> Unit)? = null

    /**
     * Counts focusAt, cancelFocus and session restarts: the result of an older focus request is
     * dropped. Written on the main thread, read by the preview capture callback (camera thread).
     */
    @Volatile private var focusRequest = 0
    /** A tap or long-press holds focus/metering on a spot (until cancelFocus or a session restart). */
    private var focusHeld = false
    /**
     * Where the held tap or long-press is, normalized in the viewfinder (as passed to [focusAt]);
     * null without one. Portrait takes the subject at that spot's distance when there is no face.
     */
    private var focusPoint: PointF? = null
    /** Long-press lock is on. Read by the preview capture callback, which tracks the lens for it. */
    @Volatile private var focusPinned = false
    /** Long-press lock: lens position (diopters) from the latest preview frame; null until one arrives. */
    @Volatile private var pinnedFocusDistance: Float? = null
    @Volatile private var viewfinderFocus: NightFocus.Reading? = null
    // Camera thread only (logPortraitLens).
    private var lensLogDistance = -1f
    private var lensLogState = -2
    private var lensLogAtMs = 0L
    /** Long-press lock: exposure is frozen once AE has settled on the spot. Camera thread reads it. */
    @Volatile private var aeLockPending = false
    /** Converged preview frames in a row while [aeLockPending]. Camera thread only. */
    private var aeSettledFrames = 0
    /** Exposure is frozen (CONTROL_AE_LOCK, applyProConfigLive). Main thread. */
    private var aeLocked = false
    private var aeLockTimeout: Job? = null

    /** Portraits are blurred and saved one at a time, off the capture path. */
    private val portraitQueue = Mutex()
    private val pendingPortraits = AtomicInteger(0)
    /** Zoom Enhance copies are made and saved one at a time, off the capture path. */
    private val enhanceQueue = Mutex()
    private val pendingEnhancements = AtomicInteger(0)
    /** What Zoom Enhance's Auto detail level decides on (read once). */
    private val deviceSpecs by lazy { ZoomEnhancer.deviceSpecs(context) }
    /**
     * The viewfinder's sensitivity (ISO x post-RAW boost / 100) from the latest preview frame;
     * null until one arrives. Zoom Enhance's Auto denoise follows it. Written on the camera thread.
     */
    @Volatile private var previewIso: Int? = null

    /** Settled auto-exposure of the running viewfinder; null while it still adjusts or nothing runs. */
    @Volatile var viewfinderMetered: NightExposure.Metered? = null
        private set

    /** The physical lens the viewfinder was on last; null when the camera doesn't say. */
    @Volatile var viewfinderLens: String? = null
        private set
    @Volatile private var isLowLight = false
    private var lowLightFrameCounter = 0
    private var lowLightPending = 0
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    /** Set on the main thread; RecordingZoom's thread reads it to zoom. */
    @Volatile private var camera: Camera? = null
    /** Written on the main thread, read by the preview capture callback (camera thread). */
    @Volatile private var currentMode: CameraMode = CameraMode.PHOTO
    private var currentPrefs: UserPreferences = UserPreferences()
    private var currentProConfig: ProConfig = ProConfig()
    private var isProMode: Boolean = false
    /** A photo is being taken with the set (slow) manual shutter; see [withSetShutter]. Main thread. */
    private var shootingWithSetShutter = false
    /** Written on the main thread, also read by the palm-timer analyzer (analysis thread). */
    @Volatile private var targetRotation: Int = Surface.ROTATION_0
    private var exposureIndex: Int = 0
    /** Last requested zoom; re-applied after a rebind (CameraX resets zoom when the camera closes). */
    @Volatile private var zoomRatio: Float = 1f
    /** Camera whose state [cameraOpenObserver] watches (the bound one), or null. */
    private var observedCameraInfo: CameraInfo? = null
    /**
     * The camera also closes without a rebind when the app goes to the background (full settings,
     * another app) and CameraX reopens it at 1x: put the requested zoom back each time it opens.
     * Observed with the lifecycle owner, so it gets the latest state on returning; reapplying the
     * same zoom to an open camera is harmless. The low-light boost is lost the same way (CameraX
     * clears it when the use cases detach). Neither closes the camera, so this can't loop.
     */
    private val cameraOpenObserver = androidx.lifecycle.Observer<CameraState> { state ->
        val cam = camera
        if (state.type == CameraState.Type.OPEN && cam != null) {
            cam.cameraControl.setZoomRatio(hardwareZoom())
            val boostOff = cam.cameraInfo.lowLightBoostState.value == androidx.camera.core.LowLightBoostState.OFF
            if (NightViewfinder.reappliesBoost(currentMode, torchOn, boostOff)) {
                Log.i(TAG, "Low-light boost: off after the camera opened, asking for it again")
                applyLowLightBoost(cam)
            }
        }
    }
    /** Visible viewfinder width / height (setViewfinderAspectRatio); null until measured. */
    private var viewfinderWOverH: Float? = null

    /** What the current session was bound with; see [BindingSpec]. Null while unbound. */
    private var boundSpec: BindingSpec? = null
    private var boundPreview: Preview? = null
    private var boundUseCases: List<UseCase> = emptyList()

    /**
     * Active sweep. Read by the analyzer on [analysisExecutor]; it is only ever cleared on
     * that executor too, so a session can be stitched/closed without racing an analyzer.
     */
    @Volatile private var panoramaSession: PanoramaSession? = null
    private val isPanoramaActive: Boolean get() = panoramaSession != null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        scope.launch(Dispatchers.IO) {
            AppStabilizerCheck.preload(context)
            GyroDelays.load(context)
        }
        scope.launch {
            GyroDelays.changes.collect {
                deviceBarrier = null
                appStabilizerMayHaveChanged()
                warmUpAppStabilizer()
            }
        }
        scope.launch {
            AppStabilizerCheck.speed.collect {
                appStabilizerMayHaveChanged()
                warmUpAppStabilizer()
            }
        }
    }

    private var lastLifecycleOwner: LifecycleOwner? = null
    private var lastSurfaceProvider: Preview.SurfaceProvider? = null
    /** Also read on the analysis thread (palm timer, via [isFrontCamera]). */
    @Volatile private var lastCameraSelector: CameraSelector? = null
    private var meteringPointProvider: MeteringPointProvider? = null
    /** Zoom presets per camera id (lens metadata never changes; capabilities refresh on every bind). */
    /** Per camera id: zoom preset ratios and the zoom label scale (ZoomPresets). */
    private val zoomPresetCache = mutableMapOf<String, Pair<List<Float>, Float>>()
    /** Per camera id: the lens stops Zoom Enhance measures digital zoom from (ZoomPresets.enhanceStops). */
    private val enhanceStopCache = mutableMapOf<String, LensStops>()

    private val actionSound = MediaActionSound().apply {
        // Preloaded so the chimes play without decode latency.
        load(MediaActionSound.START_VIDEO_RECORDING)
        load(MediaActionSound.STOP_VIDEO_RECORDING)
    }
    /** uptimeMillis of the last start chime; a recording starting during it mutes until it ends. */
    private var startChimeAt = 0L
    private var chimeUnmuteJob: Job? = null
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private val isFrontCamera: Boolean
        get() = lastCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    override fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector,
        meteringPointProvider: MeteringPointProvider
    ) {
        val cameraChanged = cameraSelector != lastCameraSelector || lifecycleOwner !== lastLifecycleOwner
        lastLifecycleOwner = lifecycleOwner
        lastSurfaceProvider = surfaceProvider
        if (lastCameraSelector != cameraSelector) viewfinderFocus = null
        lastCameraSelector = cameraSelector
        this.meteringPointProvider = meteringPointProvider

        if (cameraChanged) {
            // Avoid stale capabilities while the other camera opens; it starts at 1x.
            camera = null
            zoomRatio = 1f
        }

        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            cameraProvider = provider
            bindUseCases(provider, lifecycleOwner, surfaceProvider, cameraSelector)
        }, mainExecutor)
    }

    /**
     * Build-time options of the [Preview]. While these stay the same the bound Preview is kept
     * across rebinds, so the camera device stays open and the viewfinder keeps its surface:
     * only the capture session is reconfigured (e.g. Photo <-> Video). Mode-dependent request
     * options (video stabilization, fps pin) are applied live in [applyProConfigLive] instead.
     */
    private data class PreviewSpec(
        val owner: LifecycleOwner,
        val surfaceProvider: Preview.SurfaceProvider,
        val selector: CameraSelector,
        val aspectRatio: DomainAspectRatio,
        val macro: Boolean,
        val facePriority: Boolean,
        val lowLightMonitor: Boolean,
    )

    /** Everything a bind depends on. Equal specs mean the bound session can be kept as is. */
    private data class BindingSpec(
        val preview: PreviewSpec,
        val video: Boolean,
        val videoResolution: com.fearmikey.camera.domain.model.VideoResolution,
        /** HDR video asked for (Video modes); whether the camera can is resolved at bind time. */
        val hdrVideo: Boolean = false,
        /** Front-camera recordings mirrored like the preview ("Keep selfies as seen"). */
        val mirrorVideo: Boolean,
        /** Stabilization is the app stabilizer and these settings allow it ([appStabilizerWanted]). */
        val appStabilizer: Boolean = false,
        val gesture: Boolean,
        val codes: Boolean,
        val portraitFaces: Boolean,
        val panorama: Boolean,
        /** Scan mode's live document outline. */
        val documents: Boolean = false,
        /**
         * MAX on the back camera in Photo: ImageCapture may pick the sensor's high-resolution
         * sizes (PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE), which the standard stream
         * configurations leave out on many phones (they top out around 12MP).
         */
        val fullResolution: Boolean,
        /** Photo mode with Ultra HDR on: the ImageCapture writes JPEG_R where the camera lists it ([PhotoColor]). */
        val ultraHdr: Boolean = false,
    )

    private fun specFor(
        owner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        selector: CameraSelector,
    ): BindingSpec {
        val video = com.fearmikey.camera.domain.model.CameraModes.isVideo(currentMode)
        return BindingSpec(
            preview = PreviewSpec(
                owner = owner,
                surfaceProvider = surfaceProvider,
                selector = selector,
                aspectRatio = currentPrefs.aspectRatio,
                macro = currentPrefs.macroFocus == com.fearmikey.camera.domain.model.MacroMode.ON &&
                    selector != CameraSelector.DEFAULT_FRONT_CAMERA,
                facePriority = currentMode == CameraMode.PORTRAIT && supportsFacePriority(),
                // Always on for the rear camera: feeds both the Night chip and Auto Night, so
                // toggling either setting never rebinds.
                lowLightMonitor = selector != CameraSelector.DEFAULT_FRONT_CAMERA,
            ),
            // All video modes bind the same use cases (Slow motion / Time lapse record through
            // Camera2, but share the preview), so switching between them never rebinds.
            video = video,
            videoResolution = currentPrefs.videoResolution,
            hdrVideo = video && currentPrefs.hdrVideo,
            mirrorVideo = video && currentPrefs.mirrorSelfies,
            appStabilizer = video && appStabilizerWanted(currentPrefs, selector),
            gesture = gestureTriggerEnabled && currentMode != CameraMode.PANORAMA && !video,
            codes = currentPrefs.scanQrCodes && currentMode == CameraMode.PHOTO,
            portraitFaces = currentMode == CameraMode.PORTRAIT,
            panorama = currentMode == CameraMode.PANORAMA,
            documents = currentMode == CameraMode.SCAN,
            fullResolution = currentMode == CameraMode.PHOTO &&
                currentPrefs.resolution == ResolutionMode.MP_50 &&
                selector != CameraSelector.DEFAULT_FRONT_CAMERA,
            ultraHdr = PhotoColor.wantsUltraHdr(currentPrefs, currentMode),
        )
    }

    /** The bound ImageCapture writes Ultra HDR (JPEG_R); in-memory captures then get JPEG_R images. */
    @Volatile private var ultraHdrBound = false

    /** A session the camera refused with the JPEG_R stream: the same spec binds plain JPEG directly. */
    private var ultraHdrRejectedFor: BindingSpec? = null

    /** The camera behind [selector] lists CameraX's Ultra HDR output format (Android 14+). */
    private fun supportsUltraHdr(provider: ProcessCameraProvider, selector: CameraSelector): Boolean = try {
        val formats = ImageCapture.getImageCaptureCapabilities(provider.getCameraInfo(selector)).supportedOutputFormats
        PhotoColor.bindUltraHdr(true, android.os.Build.VERSION.SDK_INT, formats, ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read the ImageCapture output formats", e)
        false
    }

    private fun bindUseCases(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector,
    ) {
        val bindStartMs = android.os.SystemClock.elapsedRealtime()
        val spec = specFor(lifecycleOwner, surfaceProvider, cameraSelector)
        val current = boundPreview
        if (camera != null && spec == boundSpec && current != null && provider.isBound(current)) {
            // Asked for twice before the first bind ran (while the app starts): nothing to change.
            Log.i(TAG, "Already bound like this")
            applyProConfigLive()
            cameraReadyListener?.invoke()
            return
        }
        // The last session is still being opened (a second switch right after the first): only
        // unbinding everything is safe then, see SessionGate.
        val stillOpening = camera != null && !sessionGate.ready
        if (stillOpening) Log.i(TAG, "The last session is still opening: binding everything anew")
        val bindNumber = sessionGate.bind()
        val keptPreview = boundPreview?.takeIf {
            !stillOpening && camera != null && boundSpec?.preview == spec.preview && provider.isBound(it)
        }

        val aspectStrategy = when (currentPrefs.aspectRatio) {
            DomainAspectRatio.RATIO_4_3 -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            DomainAspectRatio.RATIO_16_9 -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            DomainAspectRatio.RATIO_FULL -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }

        // Aim for the sensor's full resolution (binning reduces it to ~12MP later). MAX also
        // allows the high-resolution sizes, which are only listed outside the standard stream
        // configurations on many sensors (otherwise MAX would save the same ~12MP).
        // Video modes only take snapshots while recording: the video's own 16:9 size keeps the
        // Preview + VideoCapture + ImageCapture session light (a ~50 MP third stream can make
        // the camera drop frames or ignore 60 fps).
        val captureResolutionSelector = if (spec.video) {
            val (w, h) = VideoStreamPolicy.snapshotTarget(spec.videoResolution)
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        android.util.Size(w, h),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()
        } else ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy)
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(8192, 6144),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .apply {
                if (spec.fullResolution) {
                    setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                }
            }
            .build()

        val previewResolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy)
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(1920, 1080),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val preview = keptPreview ?: run {
            val previewBuilder = Preview.Builder().setResolutionSelector(previewResolutionSelector)
            applyFocusOptions(previewBuilder)
            attachSceneMonitor(previewBuilder, spec.preview.lowLightMonitor)
            sensorFaces.configure(previewBuilder, lastCameraSelector)
            previewBuilder.build().also { it.setSurfaceProvider(surfaceProvider) }
        }

        fun buildImageCapture(ultraHdr: Boolean): ImageCapture {
            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(captureResolutionSelector)
                .setTargetRotation(targetRotation)
            // Ultra HDR: CameraX writes the JPEG_R itself (plain photos); in-memory captures get
            // JPEG_R images that the 12 MP and extended-zoom paths decode with their gain map.
            if (ultraHdr) captureBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
            applyFocusOptions(captureBuilder)
            watchSession(captureBuilder, bindNumber)
            ultraHdrBound = ultraHdr
            return captureBuilder.build().also {
                it.flashMode = currentPrefs.effectiveFlashMode.toCameraX()
            }
        }
        val rejectedBefore = spec == ultraHdrRejectedFor
        val wantUltraHdr = spec.ultraHdr && !rejectedBefore && supportsUltraHdr(provider, cameraSelector)
        if (spec.ultraHdr) {
            Log.i(
                TAG,
                if (rejectedBefore) "Photo bind: Ultra HDR rejected earlier for this session -> JPEG"
                else "Photo bind: ${PhotoColor.describeUltraHdr(true, wantUltraHdr)}"
            )
        }
        imageCapture = buildImageCapture(wantUltraHdr)
        applyCropAspect()

        imageAnalysis = null
        val wantGesture = spec.gesture
        val wantCodes = spec.codes
        val wantPortraitFaces = spec.portraitFaces
        val wantDocuments = spec.documents
        documentListener?.let { l -> mainExecutor.execute { l(DocumentFrame.EMPTY) } }
        // A new analyzer starts with an empty "recent codes" set, so clear the UI too.
        codeScanListener?.let { l -> mainExecutor.execute { l(CodeScanFrame.EMPTY) } }
        // The old Portrait analyzer has its own threads: stop them before clearing the UI, so
        // a frame still in the works cannot reappear after the clear.
        portraitAnalyzer?.close()
        portraitAnalyzer = null
        PortraitNetworks.setOpen(wantPortraitFaces, currentPrefs.limits.portraitKeepMs)
        if (spec.video) PortraitNetworks.makeRoom()
        portraitFacesListener?.let { l -> mainExecutor.execute { l(PortraitFaceFrame.EMPTY) } }
        if (wantGesture || wantCodes || wantPortraitFaces || wantDocuments) {
            gestureAnalyzer?.close()
            val gesture = if (wantGesture) {
                GestureAnalyzer(
                    deviceRotation = ::analysisDeviceRotation,
                    loadPalmModel = { readAssetDirect(context, GestureAnalyzer.PALM_MODEL_ASSET) },
                    loadHandModel = { readAssetDirect(context, GestureAnalyzer.HAND_MODEL_ASSET) },
                    cameraFaces = sensorFaces::facesFor,
                ) { result -> gestureListener?.invoke(result) }
            } else null
            gestureAnalyzer = gesture
            val codes = if (wantCodes) CodeScanAnalyzer { frame ->
                mainExecutor.execute { codeScanListener?.invoke(frame) }
            } else null
            val portraitFaces = if (wantPortraitFaces) PortraitFaceAnalyzer(
                deviceRotation = ::analysisDeviceRotation,
                // Live blur preview with the capture's own network and the current aperture.
                prepareBlur = { processor.preparePortrait() },
                blurStrength = { PortraitAperture.blurStrength(currentPrefs.portraitAperture) },
                // The depth network, about once a second, grades it by distance like the photo.
                // Not where memory or cores are short: people are then blurred around evenly.
                prepareDepth = if (currentPrefs.limits.portraitDepth == FeatureLevel.FULL) {
                    { processor.preparePortraitDepth() }
                } else null,
                performanceHints = context.getSystemService(android.os.PerformanceHintManager::class.java),
                // A photo being blurred needs the cores (and OpenCV's worker threads) more.
                paused = { pendingPortraits.get() > 0 },
            ) { frame ->
                mainExecutor.execute { portraitFacesListener?.invoke(frame) }
            } else null
            portraitAnalyzer = portraitFaces
            val documents = if (wantDocuments) DocumentAnalyzer { frame ->
                mainExecutor.execute { documentListener?.invoke(frame) }
            } else null
            val analyzer = FrameAnalysisRouter(gesture, codes, portraitFaces, documents)
            // QR codes and barcodes need the pixels; so does the palm timer for people a few
            // meters away (it only processes crops around the face, so the cost stays low).
            val analysisSize = when {
                wantCodes -> android.util.Size(1280, 720)
                wantDocuments -> android.util.Size(1280, 960)
                wantGesture -> android.util.Size(1280, 960)
                else -> android.util.Size(640, 480)
            }
            imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                analysisSize,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                )
                .build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }
        } else {
            gestureAnalyzer?.close()
            gestureAnalyzer = null
        }

        if (spec.panorama) {
            val analyzer = PanoramaFrameAnalyzer({ panoramaSession }) { progress ->
                mainExecutor.execute {
                    // Idle thumbnails only while idle; sweep progress only while sweeping.
                    if (progress.isIdlePreview != isPanoramaActive) panoramaProgressListener?.invoke(progress)
                }
            }
            // 4:3 keeps the full sensor field of view; the stitched height equals the
            // analysis frame's long side, so ask for as much as the stream will give.
            imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(PANO_ANALYSIS_W, PANO_ANALYSIS_H),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()
                )
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }
        }

        // A lens outside the default camera may have no recorder profiles (CamcorderProfile), so
        // CameraX can't record from it and binding VideoCapture would fail the whole session.
        // Then the preview binds without it and HybridCaptureEngine records through Camera2.
        lensVideoViaCamera2 = spec.video && LensSelectors.idOf(cameraSelector) != null &&
            !lensHasRecorderQualities(provider, cameraSelector)
        fun buildVideoCapture(dynamicRange: androidx.camera.core.DynamicRange): VideoCapture<Recorder> {
            val qualitySelector = when (spec.videoResolution) {
                com.fearmikey.camera.domain.model.VideoResolution.RES_4K ->
                    QualitySelector.from(Quality.UHD, FallbackStrategy.lowerQualityThan(Quality.UHD))
                com.fearmikey.camera.domain.model.VideoResolution.RES_1080P ->
                    QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
            }
            // CameraX 1.5 has no public codec choice: SDR uses the camera's default recorder
            // profile (H.264 on most phones), HLG 10-bit is encoded as HEVC Main10.
            val recorder = Recorder.Builder()
                .setQualitySelector(qualitySelector)
                // Its own threads, or the encoders wait for the main thread and lose sound.
                .setExecutor(RecorderExecutor.shared)
                .build()
            return VideoCapture.Builder(recorder)
                .setMirrorMode(if (spec.mirrorVideo) MirrorMode.MIRROR_MODE_ON_FRONT_ONLY else MirrorMode.MIRROR_MODE_OFF)
                .setTargetRotation(targetRotation)
                .setDynamicRange(dynamicRange)
                .also { watchSession(it, bindNumber) }
                .build()
        }
        val wantVideo = spec.video && !lensVideoViaCamera2
        var videoRange = if (wantVideo && spec.hdrVideo && hlgSupported(provider, cameraSelector)) {
            androidx.camera.core.DynamicRange.HLG_10_BIT
        } else androidx.camera.core.DynamicRange.SDR
        videoCapture = if (wantVideo) buildVideoCapture(videoRange) else null

        // Only bind what's necessary for the current mode.
        val useCases = mutableListOf<UseCase>(preview, imageCapture!!)
        videoCapture?.let { useCases.add(it) }
        imageAnalysis?.let { useCases.add(it) }

        val smooth = if (wantVideo && spec.appStabilizer) prepareAppStabilizer(provider, cameraSelector) else null
        var smoothBound: AppStabilizerProcessor? = null
        /** Binds [useCases], with the app's own stabilizer on the recorder's stream when it is to run. */
        fun bindAll(): Camera {
            smoothBound = null
            if (smooth != null && useCases.any { it === videoCapture }) {
                try {
                    val group = androidx.camera.core.UseCaseGroup.Builder().addEffect(AppStabilizerEffect(smooth))
                    useCases.forEach { group.addUseCase(it) }
                    return provider.bindToLifecycle(lifecycleOwner, cameraSelector, group.build()).also { smoothBound = smooth }
                } catch (e: Exception) {
                    Log.w(TAG, "App stabilizer: bind failed, using the phone's: ${e.message}")
                }
            }
            return provider.bindToLifecycle(lifecycleOwner, cameraSelector, *useCases.toTypedArray())
        }

        var bound: Camera? = null
        var degraded = false
        if (keptPreview != null) {
            // Fast path: swap only the other use cases. The Preview stays attached, so CameraX
            // reconfigures the capture session without closing and reopening the camera.
            try {
                val stale = boundUseCases.filter { it !== keptPreview }
                if (stale.isNotEmpty()) provider.unbind(*stale.toTypedArray())
                bound = bindAll()
                Log.i(TAG, "Rebind (preview kept) SUCCESS: ${useCases.size} use cases")
            } catch (e: Exception) {
                Log.w(TAG, "Rebind with kept preview failed, doing a full bind: ${e.message}")
            }
        }
        if (bound == null) {
            try {
                provider.unbindAll()
                bound = bindAll()
                Log.i(TAG, "Binding SUCCESS: ${useCases.size} use cases")
            } catch (e: Exception) {
                Log.e(TAG, "Binding FAILED: ${e.message}", e)
                // HDR video first falls back to SDR with every use case (the camera may not
                // combine HLG with the snapshot ImageCapture or the analyzers).
                if (videoRange == androidx.camera.core.DynamicRange.HLG_10_BIT) {
                    Log.w(TAG, "HDR video: bind with HLG 10-bit failed, falling back to SDR")
                    videoCapture?.let { useCases.remove(it) }
                    videoRange = androidx.camera.core.DynamicRange.SDR
                    videoCapture = buildVideoCapture(videoRange).also { useCases.add(it) }
                    try {
                        provider.unbindAll()
                        bound = bindAll()
                        Log.i(TAG, "Binding SUCCESS (SDR video fallback): ${useCases.size} use cases")
                    } catch (e3: Exception) {
                        Log.e(TAG, "SDR video fallback binding FAILED: ${e3.message}")
                    }
                }
                // An Ultra HDR stream the camera can't combine with the others: plain JPEG first.
                if (bound == null && ultraHdrBound) {
                    try {
                        provider.unbindAll()
                        val plain = buildImageCapture(false)
                        useCases[useCases.indexOf(imageCapture!!)] = plain
                        imageCapture = plain
                        applyCropAspect()
                        bound = bindAll()
                        ultraHdrRejectedFor = spec
                        Log.w(TAG, "Photo bind: Ultra HDR rejected in this session -> JPEG")
                    } catch (e2: Exception) {
                        Log.e(TAG, "Binding without Ultra HDR FAILED: ${e2.message}", e2)
                    }
                }
            }
            if (bound == null) {
                // Fallback: bind the essentials for the current mode.
                try {
                    provider.unbindAll()
                    val essential = videoCapture?.let { listOf(preview, it) } ?: listOf(preview, imageCapture!!)
                    useCases.retainAll(essential)
                    degraded = true
                    bound = bindAll()
                    Log.i(TAG, "Fallback Binding SUCCESS")
                } catch (e2: Exception) {
                    Log.e(TAG, "Fallback Binding FAILED: ${e2.message}")
                    useCases.clear()
                }
            }
        }
        // Set up once and kept outside Video, so the next Video bind has it from the start.
        val before = appStabilizer
        appStabilizer = smoothBound
        if (smooth != null && smooth !== smoothBound) smooth.release()
        if (before != null && before !== smoothBound && before !== smooth) {
            if (before.usable && appStabilizerReady == null) appStabilizerReady = before else before.release()
        }
        if (currentPrefs.videoStabilization != com.fearmikey.camera.domain.model.VideoStabilization.STANDARD) {
            appStabilizerReady?.release()
            appStabilizerReady = null
        }
        camera = bound
        observedCameraInfo?.cameraState?.removeObserver(cameraOpenObserver)
        observedCameraInfo = bound?.cameraInfo
        bound?.cameraInfo?.cameraState?.observe(lifecycleOwner, cameraOpenObserver)
        // A degraded (essentials-only) session never counts as matching, so the next change rebinds.
        // Without the app stabilizer because it is still starting: bound again once it is ready.
        boundSpec = if (bound != null && !degraded) {
            spec.copy(appStabilizer = spec.appStabilizer && appStabilizerStarting == null && (smoothBound != null || AppStabilizerCheck.speed.value != AppStabilizerBudget.Speed.Unusable))
        } else null
        if (bound != null && appStabilizerBarrier(currentPrefs, cameraSelector) == null) AppStabilizerCheck.request(context, delayMs = 2_000)
        boundPreview = if (bound != null) preview else null
        boundUseCases = useCases.toList()
        // Runs on the main thread: a slow bind is UI jank (e.g. restoring after a Camera2 recording).
        Log.i(TAG, "bindUseCases: ${android.os.SystemClock.elapsedRealtime() - bindStartMs} ms on the main thread")
        val videoBound = bound != null && videoCapture != null && boundUseCases.any { it === videoCapture }
        boundVideoHlg = videoBound && videoRange == androidx.camera.core.DynamicRange.HLG_10_BIT
        streamMinFrameDurationNs = if (videoBound) {
            videoStreamMinFrameDurationNs(bound!!, preview, spec.videoResolution, videoRange)
        } else null
        lastFpsChoice = null
        synchronized(lowLightFps) { lowLightFps.reset() }
        if (videoBound && spec.hdrVideo) {
            Log.i(TAG, "HDR video: recording ${if (boundVideoHlg) "HLG 10-bit (HEVC)" else "SDR"}")
        }
        if (bound != null && spec.video) {
            Log.i(
                TAG,
                "Video bind: ImageCapture ${imageCapture?.resolutionInfo?.resolution}, " +
                    "preview ${preview.resolutionInfo?.resolution}, stream min frame ${streamMinFrameDurationNs} ns"
            )
        }
        // The session restarted: what a tap or long-press held does not carry over (and a frozen
        // exposure must not be re-applied to a session that hasn't metered yet).
        val hadFocusHold = focusHeld
        resetFocusHold()
        loggedStabilization = null
        loggedUnderwater = null
        zoomTrace = null
        camera?.let { cam ->
            sensorClockIsRealtime = sensorClockIsRealtime(cam)
            if (hadFocusHold) cam.cameraControl.cancelFocusAndMetering()
            applyProConfigLive()
            applyLowLightBoost(cam)
            if (zoomRatio != 1f) cam.cameraControl.setZoomRatio(hardwareZoom())
            if (exposureIndex != 0) {
                val range = cam.cameraInfo.exposureState.exposureCompensationRange
                cam.cameraControl.setExposureCompensationIndex(exposureIndex.coerceIn(range.lower, range.upper))
            }
            cameraReadyListener?.invoke()
        }
        if (hadFocusHold) focusReleasedListener?.invoke()
    }

    /** The app's own stabilizer on the bound recorder's stream (the app stabilizer); null = not in use. */
    @Volatile private var appStabilizer: AppStabilizerProcessor? = null

    private var loggedAppStabilizer: String? = null

    private var deviceBarrier: Triple<CameraSelector, Boolean, String?>? = null

    private fun appStabilizerRequest(prefs: UserPreferences, selector: CameraSelector?) = AppStabilizerPolicy.Request(
        standard = prefs.videoStabilization == com.fearmikey.camera.domain.model.VideoStabilization.STANDARD,
        frontCamera = selector == CameraSelector.DEFAULT_FRONT_CAMERA,
        fullHd = prefs.videoResolution == com.fearmikey.camera.domain.model.VideoResolution.RES_1080P,
        fps = prefs.videoFrameRate.fps,
        hdr = prefs.hdrVideo,
    )

    /** Why the settings or the phone itself rule the app's stabilizer out; null = nothing does. */
    private fun appStabilizerBarrier(prefs: UserPreferences, selector: CameraSelector?): String? =
        AppStabilizerPolicy.refusal(appStabilizerRequest(prefs, selector)) ?: run {
            val provider = cameraProvider
            if (provider == null || selector == null) return "no camera yet"
            val forced = AppStabilizerCheck.forced(context)
            val known = deviceBarrier?.takeIf { it.first == selector && it.second == forced }
                ?: Triple(selector, forced, try {
                    appStabilizerDevice(provider, selector).second
                } catch (e: Exception) {
                    "the camera's data can't be read"
                }).also { deviceBarrier = it }
            known.third
        }

    /** Standard is to record with the app's own stabilizer. Otherwise the phone's does it, with #forZoom. */
    private fun appStabilizerWanted(prefs: UserPreferences, selector: CameraSelector?): Boolean {
        val force = AppStabilizerCheck.force(context)
        val refusal = appStabilizerBarrier(prefs, selector)
            ?: "forced to the phone's".takeIf { force == AppStabilizerCheck.Force.PHONE }
            ?: "its graphics setup is still running".takeIf { appStabilizerStarting != null }
            ?: AppStabilizerCheck.speed.value.let { speed ->
                val forced = AppStabilizerCheck.forced(context) && speed != AppStabilizerBudget.Speed.Unusable
                AppStabilizerBudget.refusal(speed).takeUnless { forced }
            }
        if (prefs.videoStabilization == com.fearmikey.camera.domain.model.VideoStabilization.STANDARD) logAppStabilizer(refusal)
        return refusal == null
    }

    private fun logAppStabilizer(refusal: String?) {
        if (refusal == loggedAppStabilizer) return
        loggedAppStabilizer = refusal
        if (refusal != null) Log.i(TAG, "App stabilizer: leaving it to the phone's, $refusal")
    }

    /** The camera behind [selector] and why the app stabilizer can't run on it (null = it can). */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun appStabilizerDevice(provider: ProcessCameraProvider, selector: CameraSelector): Pair<androidx.camera.camera2.interop.Camera2CameraInfo, String?> {
        val info = androidx.camera.camera2.interop.Camera2CameraInfo.from(selector.filter(provider.availableCameraInfos).first())
        return info to AppStabilizerPolicy.refusal(
            AppStabilizerPolicy.Device(
                gyro = GyroSource.available(context),
                gyroOffsetKnown = GyroDelays.lateNanos(context) != null || AppStabilizerCheck.forced(context),
                sharedClock = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    android.hardware.camera2.CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                opticalModes = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
            )
        )
    }

    /** The stabilizer, set up for the camera behind [selector]; null (logged) when it can't run there. */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun prepareAppStabilizer(provider: ProcessCameraProvider, selector: CameraSelector): AppStabilizerProcessor? = try {
        val (info, refusal) = appStabilizerDevice(provider, selector)
        val orientation = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        logAppStabilizer(refusal)
        val processor = if (refusal != null) null else appStabilizer ?: newAppStabilizer()
        when (processor?.startedSoon()) {
            true -> processor.also { it.camera(info.cameraId, orientation) }
            false -> {
                AppStabilizerCheck.failed()
                processor.release()
                null
            }
            null -> {
                // Slow to start: Standard for now, and the app stabilizer as soon as it is ready.
                if (processor != null) awaitAppStabilizer(processor)
                null
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "App stabilizer: using the phone's, setup failed", e)
        AppStabilizerCheck.failed()
        null
    }

    /** Its GL setup is still running; the camera is bound without it meanwhile. */
    private var appStabilizerStarting: AppStabilizerProcessor? = null
    /** Set up, and not bound yet. */
    private var appStabilizerReady: AppStabilizerProcessor? = null

    private fun awaitAppStabilizer(processor: AppStabilizerProcessor) {
        if (appStabilizerStarting != null) return
        appStabilizerStarting = processor
        processor.whenStarted(mainExecutor) { ok ->
            if (appStabilizerStarting !== processor) return@whenStarted // let go of meanwhile
            appStabilizerStarting = null
            if (ok) appStabilizerReady = processor else processor.release()
            if (!ok) AppStabilizerCheck.failed()
            appStabilizerMayHaveChanged()
        }
    }

    /**
     * Sets the stabilizer up while the camera shows Photo, once it runs: a few ms on its own threads
     * and no frame memory. Going to Video then binds once, with it in place.
     */
    private fun warmUpAppStabilizer() {
        val provider = cameraProvider ?: return
        val selector = lastCameraSelector ?: return
        if (!sessionGate.ready || appStabilizer != null || appStabilizerReady != null || appStabilizerStarting != null) return
        if (com.fearmikey.camera.domain.model.CameraModes.isVideo(currentMode) || !appStabilizerWanted(currentPrefs, selector)) return
        try {
            if (appStabilizerDevice(provider, selector).second == null) newAppStabilizer()?.let(::awaitAppStabilizer)
        } catch (e: Exception) {
            Log.w(TAG, "App stabilizer: not set up ahead: ${e.message}")
        }
    }

    /**
     * With as much look-ahead as the free memory allows, the one set up earlier if it matches; null
     * (logged) when memory doesn't allow any.
     */
    private fun newAppStabilizer(): AppStabilizerProcessor? {
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        val memory = android.app.ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val forced = AppStabilizerCheck.forced(context)
        val fits = AppStabilizerBudget.lookAhead(manager.isLowRamDevice, memory.availMem, memory.threshold, 1920, 1080)
        val lookAhead = fits ?: AppStabilizerBudget.LOOK_AHEADS.last().takeIf { forced }
        Log.i(TAG, "App stabilizer: ${memory.availMem / 1_000_000} MB free (Android's limit ${memory.threshold / 1_000_000}, low-RAM phone " +
            "${manager.isLowRamDevice}) -> ${lookAhead?.let { "$it frames of look-ahead" } ?: "too little, using the phone's"}${if (forced) ", forced" else ""}")
        val ready = appStabilizerReady
        appStabilizerReady = null
        if (ready != null && ready.usable && ready.lookAhead == lookAhead) return ready
        ready?.release()
        if (lookAhead == null) return null
        releaseAppStabilizerWith(lastLifecycleOwner)
        return AppStabilizerProcessor(context, lookAhead, ::onAppStabilizerFailure) { AppStabilizerCheck.fellBehind(context) }
    }

    /**
     * The setting, the speed check, the GL setup or a clip changed whether the app stabilizer runs: binds
     * again if so. Not before the current session is open and delivers frames ([SessionGate]);
     * [onSessionReady] comes back here then.
     */
    private fun appStabilizerMayHaveChanged() {
        if (activeRecording != null || camera == null || !com.fearmikey.camera.domain.model.CameraModes.isVideo(currentMode)) return
        val wanted = appStabilizerWanted(currentPrefs, lastCameraSelector)
        if (wanted == (boundSpec?.appStabilizer == true)) return
        if (!sessionGate.ready) {
            Log.i(TAG, "App stabilizer: ${if (wanted) "on" else "off"} once the camera's session is open")
            return
        }
        rebind()
    }

    private fun letGoOfAppStabilizer() {
        listOfNotNull(appStabilizer, appStabilizerStarting, appStabilizerReady).distinct().forEach { it.release() }
        appStabilizer = null
        appStabilizerStarting = null
        appStabilizerReady = null
    }

    /** Test data of the running clip in debuggable builds, when the app stabilizer doesn't write it. */
    @Volatile private var clipData: ClipDataRecorder? = null

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun startClipData(name: String): ClipDataRecorder? = camera?.let {
        val id = androidx.camera.camera2.interop.Camera2CameraInfo.from(it.cameraInfo).cameraId
        ClipDataRecorder.start(context, id, name, "${currentPrefs.videoStabilization} running as ${stabilizationNote()}")
    }

    private var appStabilizerOwner: LifecycleOwner? = null

    /** The activity is gone for good: nothing else would let go of the stabilizer's threads and GL context. */
    private fun releaseAppStabilizerWith(owner: LifecycleOwner?) {
        if (owner == null || owner === appStabilizerOwner) return
        appStabilizerOwner = owner
        owner.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                letGoOfAppStabilizer()
                appStabilizerOwner = null
            }
        })
    }

    /** Any thread. Without a recording Standard takes over at once, else after it. */
    private fun onAppStabilizerFailure(reason: String) {
        mainExecutor.execute {
            Log.w(TAG, "App stabilizer: using the phone's from now on, $reason")
            AppStabilizerCheck.failed()
            appStabilizerMayHaveChanged()
        }
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun sensorClockIsRealtime(cam: Camera): Boolean = runCatching {
        androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
            .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
    }.getOrNull() == android.hardware.camera2.CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    /** Written on the camera's thread only. */
    @Volatile private var deliveredFrames = 0L

    override fun deliveredFrames(): Long = deliveredFrames

    /** The bound VideoCapture records 10-bit HLG (HDR video on and supported). Main thread. */
    private var boundVideoHlg = false

    /** Whether the camera's CameraX recorder can record HLG 10-bit, per lens selector (logged once each). */
    private val hlgSupportCache = HashMap<CameraSelector, Boolean>()

    private fun hlgSupported(provider: ProcessCameraProvider, selector: CameraSelector): Boolean =
        hlgSupportCache.getOrPut(selector) {
            val ranges = try {
                selector.filter(provider.availableCameraInfos).firstOrNull()
                    ?.let { Recorder.getVideoCapabilities(it).supportedDynamicRanges }
                    .orEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't query video dynamic ranges", e)
                emptySet()
            }
            val supported = androidx.camera.core.DynamicRange.HLG_10_BIT in ranges
            Log.i(TAG, VideoEncodingPolicy.hdrFor(requested = true, hlgSupported = supported, supportedRanges = ranges.toString()).reason)
            supported
        }

    /** Video on the bound lens goes through Camera2 (no CameraX recorder qualities). Main thread. */
    @Volatile private var lensVideoViaCamera2 = false
    override val videoNeedsCamera2: Boolean get() = lensVideoViaCamera2

    /** Recorder qualities per lens id (asked on every video bind; never changes). */
    private val recorderQualityCache = HashMap<String, Boolean>()

    @Suppress("DEPRECATION")
    private fun lensHasRecorderQualities(provider: ProcessCameraProvider, selector: CameraSelector): Boolean {
        val id = LensSelectors.idOf(selector) ?: return true
        return recorderQualityCache.getOrPut(id) {
            try {
                val info = selector.filter(provider.availableCameraInfos).firstOrNull()
                info != null && QualitySelector.getSupportedQualities(info).isNotEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't query recorder qualities", e)
                false
            }.also { Log.i(TAG, "Lens $id: CameraX recording ${if (it) "available" else "unavailable, using Camera2"}") }
        }
    }

    // The lens scan reads Camera2 characteristics (Camera2Provider; HybridCaptureEngine asks it).
    override fun getRearLenses(): List<com.fearmikey.camera.domain.model.RearLens> = emptyList()

    /** The session of the latest bind; the app stabilizer's own binds wait for it. */
    private val sessionGate = com.fearmikey.camera.domain.model.SessionGate()
    /**
     * Camera frames until the app stabilizer is looked at again after a recording, 0 = not due. Not
     * SessionGate.unsettle: that would make a QuickTake's way back to Photo reopen the camera.
     */
    private val appStabilizerRecheck = java.util.concurrent.atomic.AtomicInteger()

    private fun appStabilizerRecheckDue(): Boolean = appStabilizerRecheck.get() > 0 && appStabilizerRecheck.decrementAndGet() == 0

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun watchSession(builder: androidx.camera.core.ExtendableBuilder<*>, bindNumber: Int) {
        Camera2Interop.Extender(builder).setSessionStateCallback(object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: android.hardware.camera2.CameraCaptureSession) = sessionGate.configured(bindNumber, session)
            override fun onConfigureFailed(session: android.hardware.camera2.CameraCaptureSession) = Unit
            override fun onClosed(session: android.hardware.camera2.CameraCaptureSession) = sessionGate.closed(session)
        })
    }

    private fun onSessionReady() {
        appStabilizerMayHaveChanged()
        warmUpAppStabilizer()
    }

    /** Macro AF and Portrait face-priority 3A via Camera2 interop (build-time options). */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyFocusOptions(builder: Any) {
        val extender = when (builder) {
            is Preview.Builder -> Camera2Interop.Extender(builder)
            is ImageCapture.Builder -> Camera2Interop.Extender(builder)
            else -> return
        }
        if (currentPrefs.macroFocus == com.fearmikey.camera.domain.model.MacroMode.ON && !isFrontCamera) {
            extender.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_MACRO
            )
        }
        // Portrait: let the camera's own face detection drive focus, exposure and white
        // balance (FACE_PRIORITY keeps the AE/AF/AWB modes we set, unlike other scene modes).
        if (currentMode == CameraMode.PORTRAIT && supportsFacePriority()) {
            extender.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_MODE,
                android.hardware.camera2.CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
            )
            extender.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_SCENE_MODE,
                android.hardware.camera2.CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY
            )
        }
    }

    /** Last stabilization choice logged; cleared on every bind. */
    private var loggedStabilization: Pair<String, VideoStabilizationPolicy.Choice>? = null

    /**
     * Standard currently runs as Strong because of the zoom (VideoStabilizationPolicy.forZoom).
     * Decided in Video mode BEFORE recording, as soon as the zoom rests, and left alone during a
     * recording: changing the mode can make the camera reconfigure its streams (a short freeze) and
     * changes the crop, which must not end up in the clip, and the viewfinder should already show
     * what the clip starts with. Main thread.
     */
    private var strongForZoom = false

    /**
     * The app's own stabilizer records. While it is still in the recorder's stream, the camera's own
     * stay off, whatever was just chosen. The other video modes record through Camera2, without it.
     */
    private fun ownStabilizer() = appStabilizer != null && currentMode == CameraMode.VIDEO

    private fun effectiveStabilization() =
        if (strongForZoom) com.fearmikey.camera.domain.model.VideoStabilization.STRONG else currentPrefs.videoStabilization

    /** For the log: what stabilizes a video now, and why it isn't the app's own. */
    private fun stabilizationNote(): String = when {
        ownStabilizer() -> "${currentPrefs.videoStabilization}, the app's own"
        else -> "${effectiveStabilization()}" + (if (strongForZoom) " (set to Standard, Strong because of the zoom)" else "") + ", the phone's" +
            (loggedAppStabilizer?.takeIf { currentPrefs.videoStabilization == com.fearmikey.camera.domain.model.VideoStabilization.STANDARD }?.let { " ($it)" } ?: "")
    }

    private val _recordingCrop = kotlinx.coroutines.flow.MutableStateFlow(1f)
    override val recordingCrop: kotlinx.coroutines.flow.StateFlow<Float> = _recordingCrop

    /** Zoom relative to the main camera, also on a rear lens CameraX opens on its own. */
    private fun totalZoom(): Float = zoomRatio * (LensSelectors.labelScaleOf(lastCameraSelector) ?: 1f)

    private fun updateStrongForZoom(videoModes: IntArray?) {
        if (activeRecording != null) return
        strongForZoom = currentMode == CameraMode.VIDEO && !ownStabilizer() &&
            currentPrefs.videoStabilization != com.fearmikey.camera.domain.model.VideoStabilization.STRONG &&
            VideoStabilizationPolicy.forZoom(
                currentPrefs.videoStabilization, totalZoom(), strongForZoom, videoModes,
                guaranteedSize = currentPrefs.videoResolution == com.fearmikey.camera.domain.model.VideoResolution.RES_1080P &&
                    (currentPrefs.videoFrameRate.fps ?: 30) <= 30,
            ) == com.fearmikey.camera.domain.model.VideoStabilization.STRONG
    }

    /** Runs once the zoom has rested for [ZOOM_REST_MS], and after a recording. */
    private val stabilizationCheck = Runnable {
        val cam = camera
        if (cam != null && currentMode == CameraMode.VIDEO && activeRecording == null) {
            val before = strongForZoom
            videoStabilization(cam)
            if (strongForZoom != before) {
                stabilizationSwitch = StabilizationSwitch(SystemClock.elapsedRealtime())
                applyProConfigLive()
            }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun checkStabilizationSoon() {
        mainHandler.removeCallbacks(stabilizationCheck)
        mainHandler.postDelayed(stabilizationCheck, ZOOM_REST_MS)
    }

    /** What a stabilization change did to the viewfinder, for the log. Camera thread after creation. */
    private class StabilizationSwitch(val atMs: Long) {
        var lastFrameNanos = 0L
        var longestGapNanos = 0L
        var reportedAfterMs: Long? = null
    }

    @Volatile private var stabilizationSwitch: StabilizationSwitch? = null

    /**
     * Camera2 stabilization modes for the bound camera (see [VideoStabilizationPolicy]): live
     * request options rather than CameraX's Preview/VideoCapture stabilization setters (1.4+), so
     * Photo <-> Video keeps the bound Preview. Logged once per bind and on every change.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun videoStabilization(cam: Camera): VideoStabilizationPolicy.Choice {
        val info = try {
            androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
        } catch (e: Exception) {
            null
        }
        val electronic = info?.getCameraCharacteristic(
            android.hardware.camera2.CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
        )
        val optical = info?.getCameraCharacteristic(
            android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
        )
        updateStrongForZoom(electronic)
        val own = ownStabilizer()
        val setting = if (own) "STANDARD, the app's own" else effectiveStabilization().name
        val choice = if (own) VideoStabilizationPolicy.forOwn(optical)
        else VideoStabilizationPolicy.choose(effectiveStabilization(), electronic, optical, android.os.Build.VERSION.SDK_INT)
        if (loggedStabilization != setting to choice) {
            loggedStabilization = setting to choice
            val why = if (strongForZoom) " (set to Standard, Strong for a zoom of ${"%.1f".format(java.util.Locale.US, totalZoom())}x)" else ""
            Log.i(TAG, VideoStabilizationPolicy.describe(setting, electronic, optical, choice) + why)
        }
        return choice
    }

    /**
     * Applies live request options without rebinding: manual controls (so sliders update the
     * preview smoothly), the panorama AE/AWB lock, the long-press lock's frozen exposure
     * ([aeLocked]), and in video modes stabilization and the
     * requested frame rate (so switching between photo/video modes keeps the bound Preview).
     * Camera2CameraControl replaces the whole set each call, so everything is rebuilt here.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyProConfigLive(): com.google.common.util.concurrent.ListenableFuture<Void>? {
        _recordingCrop.value = if (ownStabilizer()) (1 / (1 - com.fearmikey.camera.domain.stabilizer.PanStabilizer.CROP)).toFloat() else 1f
        val cam = camera ?: return null
        val builder = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
        if (com.fearmikey.camera.domain.model.CameraModes.isVideo(currentMode)) {
            val stabilization = videoStabilization(cam)
            builder.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                stabilization.videoMode,
            )
            stabilization.opticalMode?.let {
                builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, it)
            }
            val choice = if (currentMode == CameraMode.VIDEO) {
                // Optimize FPS: a 60 fps setting runs at 30 while the scene is dark (LowLightFps).
                val requested = currentPrefs.videoFrameRate.fps
                val fps = LowLightFps.effectiveFps(requested, currentPrefs.optimizeFps, lowLightFps.throttled)
                VideoStreamPolicy.choose(aeFpsRanges(cam), fps, streamMinFrameDurationNs).let {
                    if (fps != requested) it.copy(reason = "Optimize FPS, low light: ${it.reason}") else it
                }
            } else null
            choice?.range?.let {
                builder.setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(it.lower, it.upper)
                )
            }
            // Once per bind and per change (this runs for every slider move and focus lock).
            if (choice != null && choice != lastFpsChoice) {
                lastFpsChoice = choice
                Log.i(TAG, "Video AE fps range: ${choice.reason}")
            }
        }
        if (CameraModes.brightensViewfinder(currentMode)) {
            NightViewfinder.fpsRange(aeFpsRanges(cam).map { it.lower to it.upper })?.let { (lower, upper) ->
                builder.setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(lower, upper)
                )
            }
        }
        if (isPanoramaActive) {
            // Constant exposure and color across the sweep avoids visible bands at seams.
            builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_LOCK, true)
            builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        if (aeLocked) {
            // Long-press AE/AF lock: exposure stays as metered on the spot while the picture is
            // recomposed. The brightness slider (exposure compensation) still applies on top.
            builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (isProMode) {
            val cfg = currentProConfig
            if (cfg.iso != null || cfg.shutterSpeedNs != null) {
                // Manual exposure needs both values; fill the missing one with a sane default.
                val iso = cfg.iso ?: ProConfig.MANUAL_DEFAULT_ISO
                val shutter = cfg.shutterSpeedNs ?: ProConfig.MANUAL_DEFAULT_SHUTTER_NS
                // The viewfinder would run at the shutter speed (1/2 s = two frames a second), so
                // a slow shutter is only shown as its brightness; the shot gets the real one
                // (withSetShutter).
                val view = if (shootingWithSetShutter) {
                    ViewfinderExposure(shutter, iso, null)
                } else {
                    val c2 = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
                    ViewfinderExposure.of(
                        shutter, iso,
                        maxIso = c2.getCameraCharacteristic(
                            android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
                        )?.upper ?: iso,
                        maxBoost = c2.getCameraCharacteristic(
                            android.hardware.camera2.CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE
                        )?.upper,
                    )
                }
                builder.setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE,
                    android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE_OFF
                )
                builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_SENSITIVITY, view.iso)
                builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME, view.shutterNs)
                view.boost?.let {
                    builder.setCaptureRequestOption(
                        android.hardware.camera2.CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it
                    )
                }
            }
            cfg.focusDistance?.let {
                builder.setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                    android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_OFF
                )
                builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.LENS_FOCUS_DISTANCE, it)
            }
            cfg.whiteBalanceKelvin?.let { kelvin ->
                builder.setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE,
                    awbPresetFor(kelvin)
                )
            }
        }
        applyUnderwaterOptions(builder, cam)
        return try {
            androidx.camera.camera2.interop.Camera2CameraControl.from(cam.cameraControl)
                .setCaptureRequestOptions(builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "Unable to apply manual controls: ${e.message}")
            null
        }
    }

    /** What [applyLowLightBoost] asked the bound camera for last. */
    private var lowLightBoostOn = false

    /** The torch as last requested; it and the low-light boost exclude each other. */
    private var torchOn = false

    /**
     * Night and Astro: Android 15's low-light boost for the viewfinder, on cameras that have it
     * (it only acts when the scene is dark). Without it the lower frame rate from
     * [NightViewfinder] is all the viewfinder gets. The photo itself is metered on its own.
     */
    private fun applyLowLightBoost(cam: Camera) {
        val wanted = CameraModes.brightensViewfinder(currentMode)
        if (!wanted && !lowLightBoostOn) return
        if (!cam.cameraInfo.isLowLightBoostSupported) {
            lowLightBoostOn = false
            if (wanted) Log.i(TAG, "Low-light boost: not offered by this camera")
            return
        }
        lowLightBoostOn = wanted
        val done = cam.cameraControl.enableLowLightBoostAsync(wanted)
        done.addListener({
            try {
                done.get()
                Log.i(TAG, "Low-light boost: ${if (wanted) "on" else "off"}")
            } catch (e: Exception) {
                Log.w(TAG, "Low-light boost not changed: ${e.cause?.message ?: e.message}")
            }
        }, mainExecutor)
    }

    /**
     * Runs [shoot] with the manual shutter that was set. The viewfinder only shows a slow
     * shutter's brightness (see [ViewfinderExposure]); for the photo the stream is switched to
     * the real exposure, and [setShutterDone] switches it back once the frame is in. The
     * viewfinder stands still for that long, as it does during any long exposure.
     */
    private fun withSetShutter(shoot: () -> Unit) {
        val shutter = currentProConfig.shutterSpeedNs
        if (!isProMode || shutter == null || !ViewfinderExposure.isSimulated(shutter) || shootingWithSetShutter) {
            shoot()
            return
        }
        shootingWithSetShutter = true
        val applied = applyProConfigLive()
        var started = false
        val start = Runnable {
            if (!started) {
                started = true
                shoot()
            }
        }
        if (applied == null) {
            start.run()
            return
        }
        // Completes with the first frame that carries the new exposure. Never wait on it for
        // good: a camera that closes meanwhile must not leave the shutter hanging.
        applied.addListener(start, mainExecutor)
        scope.launch {
            delay(shutter / 1_000_000 * 2 + SET_SHUTTER_APPLY_MARGIN_MS)
            start.run()
        }
    }

    /** The photo's frame is in (or failed): the viewfinder gets its fast exposure back. Main thread. */
    private fun setShutterDone() {
        if (!shootingWithSetShutter) return
        shootingWithSetShutter = false
        applyProConfigLive()
    }

    /** Last Underwater state logged (camera id, setting on, in camera); cleared on every bind. */
    private var loggedUnderwater: Triple<String, Boolean, Boolean>? = null

    /** Underwater mode for the bound camera ([UnderwaterOptions]); null when it can't be asked. */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun underwaterChoice(cam: Camera): UnderwaterOptions.Choice? = try {
        val c2 = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        UnderwaterOptions.forCamera(c2.cameraId, manager.getCameraCharacteristics(c2.cameraId))
    } catch (e: Exception) {
        Log.w(TAG, "Underwater: can't read the camera's characteristics: ${e.message}")
        null
    }

    /**
     * Underwater mode as live request options (so the viewfinder, photos and video all get it):
     * the underwater white balance in the camera's own color pipeline when the camera allows it.
     * Not with Pro mode's own white balance or during a panorama sweep (which locks AWB).
     * Logs which path is used once per bind and per change.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyUnderwaterOptions(builder: androidx.camera.camera2.interop.CaptureRequestOptions.Builder, cam: Camera) {
        val on = currentPrefs.underwater
        val choice = if (on) underwaterChoice(cam) else null
        val proWhiteBalance = isProMode && currentProConfig.whiteBalanceKelvin != null
        val wb = choice?.whiteBalance?.takeIf { !proWhiteBalance && !isPanoramaActive }
        val id = try {
            androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo).cameraId
        } catch (e: Exception) {
            ""
        }
        val state = Triple(id, on, wb != null)
        if (loggedUnderwater != state && (on || loggedUnderwater?.second == true)) {
            Log.i(
                TAG,
                when {
                    !on -> "Underwater: off"
                    wb != null -> "Underwater: in camera (camera $id, ${choice?.reason})"
                    choice?.inCamera == true -> "Underwater: paused for Pro white balance / panorama"
                    else -> "Underwater: camera $id can't (${choice?.reason ?: "unknown"}) -> photos corrected after saving, " +
                        "viewfinder tinted, video as shot"
                }
            )
        }
        loggedUnderwater = state
        if (wb == null) return
        for ((key, value) in UnderwaterOptions.options(wb)) builder.setCaptureRequestOption(key, value)
    }

    override fun underwaterInCamera(): Boolean {
        val cam = camera ?: return false
        return underwaterChoice(cam)?.inCamera == true
    }

    /**
     * Underwater mode's photo fallback for cameras that can't do it ([underwaterInCamera]
     * false): corrects the saved photo at [uri] in the background ([UnderwaterPhoto]), then
     * reports [uri] on the main thread (also when it was left as shot).
     */
    fun restoreUnderwaterPhoto(uri: String, onDone: (String) -> Unit) {
        scope.launch {
            withContext(Dispatchers.Default) {
                UnderwaterPhoto(context).restore(android.net.Uri.parse(uri))
            }
            onDone(uri)
        }
    }

    /** Maps a color temperature to the closest standard AWB preset (supported on all devices). */
    private fun awbPresetFor(kelvin: Int): Int = when {
        kelvin < 3300 -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        kelvin < 4600 -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        kelvin < 6000 -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        else -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
    }

    override fun setMode(mode: CameraMode) {
        if (mode == currentMode) return
        if (currentMode == CameraMode.PANORAMA) cancelPanorama()
        currentMode = mode
        synchronized(lowLightFps) { lowLightFps.reset() } // Optimize FPS starts over in Video
        // The low-light chip only exists in Photo; re-arm it for the next visit.
        if (mode != CameraMode.PHOTO && isLowLight) {
            isLowLight = false
            mainExecutor.execute { lowLightListener?.invoke(false) }
        }
        // Rebinds only if the use cases/analyzers differ (never between video modes) and
        // otherwise just refreshes the live request options (stabilization, fps).
        rebind()
    }

    override fun applySettings(prefs: UserPreferences) {
        // Resolution (12 MP vs MAX) picks the capture path per shot in capturePhoto; it also
        // rebinds when it changes BindingSpec.fullResolution (MAX's high-resolution sizes).
        val needsRebind = (prefs.aspectRatio != currentPrefs.aspectRatio) ||
            (prefs.resolution != currentPrefs.resolution) ||
            (prefs.videoResolution != currentPrefs.videoResolution) ||
            (prefs.macroFocus != currentPrefs.macroFocus) ||
            (prefs.scanQrCodes != currentPrefs.scanQrCodes) ||
            (prefs.mirrorSelfies != currentPrefs.mirrorSelfies) || // video mirror mode (build time)
            (prefs.hdrVideo != currentPrefs.hdrVideo) || // VideoCapture dynamic range (build time)
            (prefs.ultraHdr != currentPrefs.ultraHdr) // ImageCapture output format (build time)
        // Stabilization and frame rate are live request options (no rebind needed).
        val fpsChanged = (prefs.videoFrameRate != currentPrefs.videoFrameRate) ||
            (prefs.optimizeFps != currentPrefs.optimizeFps)
        val liveChanged = (prefs.videoStabilization != currentPrefs.videoStabilization) || fpsChanged
        if (fpsChanged) synchronized(lowLightFps) { lowLightFps.reset() }
        val underwaterChanged = prefs.underwater != currentPrefs.underwater
        // The app's own stabilizer sits in the recorder's stream (build time).
        val appStabilizerChanged = appStabilizerWanted(prefs, lastCameraSelector) != appStabilizerWanted(currentPrefs, lastCameraSelector)
        currentPrefs = prefs
        if (needsRebind) rebind() else if (liveChanged) applyProConfigLive()
        if (!needsRebind && !liveChanged && underwaterChanged) applyProConfigLive()
        if (!needsRebind && appStabilizerChanged) appStabilizerMayHaveChanged()
        warmUpAppStabilizer()
    }

    /** Re-binds the last configuration, e.g. after Camera2 borrowed the device. */
    fun restore() = rebind()

    private fun rebind() {
        val owner = lastLifecycleOwner
        val surface = lastSurfaceProvider
        val selector = lastCameraSelector
        if (owner != null && surface != null && selector != null) {
            if (camera != null && specFor(owner, surface, selector) == boundSpec) {
                // Nothing the session depends on changed (e.g. Video <-> Slow motion):
                // keep streaming and only refresh the live request options.
                applyProConfigLive()
                camera?.let { applyLowLightBoost(it) }
                mainExecutor.execute { cameraReadyListener?.invoke() }
                return
            }
            bindToLifecycle(owner, surface, selector, meteringPointProvider ?: { _, _, _ -> null })
        }
    }

    override fun capturePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        Log.i(TAG, "capturePhoto: mode=$currentMode, resolution=${currentPrefs.resolution}, output=${if (ultraHdrBound) "JPEG_R" else "JPEG"}")
        when {
            currentMode == CameraMode.PANORAMA -> {
                if (!isPanoramaActive) startPanorama({}, onError) else stopPanorama(onSuccess, onError)
            }
            currentMode == CameraMode.PORTRAIT -> withSetShutter { capturePortrait(onSuccess, onError) }
            currentMode == CameraMode.SCAN -> onError(Exception("Scan mode captures with captureDocument"))
            currentMode == CameraMode.SLOW_MO -> onError(Exception("Capture photo not supported in Slow Mo mode."))
            currentPrefs.resolution == ResolutionMode.MP_12 && !isFrontCamera ->
                withSetShutter { captureBinnedPhoto(onSuccess, onError) }
            else -> withSetShutter {
                val extra = extraCrop()
                if (extra > 1f) captureExtendedZoomPhoto(extra, onSuccess, onError) else captureSinglePhoto(onSuccess, onError)
            }
        }
    }

    private var videoCompletedCallback: ((String) -> Unit)? = null
    /** Error side of [stopSlowMoVideo]; when unset, a failed finalize goes to the start callback. */
    private var videoStopErrorCallback: ((Exception) -> Unit)? = null

    override fun startSlowMoVideo(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        if (currentMode == CameraMode.VIDEO) {
            startRecording(onSuccess, onError)
        } else {
            onError(UnsupportedOperationException("Slow-mo not supported in CameraXProvider"))
        }
    }

    override fun startPanorama(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        if (currentMode != CameraMode.PANORAMA || imageAnalysis == null) {
            onError(IllegalStateException("Panorama is not ready"))
            return
        }
        if (isPanoramaActive) {
            onError(IllegalStateException("Panorama already running"))
            return
        }
        panoramaSession = try {
            PanoramaSession(panoramaTanHalfFov())
        } catch (e: Throwable) {
            onError(Exception("Unable to start panorama", e))
            return
        }
        applyProConfigLive() // AE/AWB lock
        onSuccess()
    }

    override fun stopPanorama(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        if (!isPanoramaActive) {
            onError(IllegalStateException("Panorama not active"))
            return
        }
        val location = locationProvider()
        // Detach on the analysis executor: after this task no analyzer can touch the session.
        analysisExecutor.execute {
            val session = panoramaSession ?: return@execute
            panoramaSession = null
            mainExecutor.execute { applyProConfigLive() } // release AE/AWB lock
            scope.launch(Dispatchers.Default) {
                try {
                    val bitmap = session.stitch() ?: throw PanoramaTooShortException()
                    session.close()
                    val uri = try {
                        mediaSaver.saveJpeg(bitmap, "PANO", location)
                    } finally {
                        bitmap.recycle()
                    }
                    withContext(Dispatchers.Main) {
                        if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save panorama"))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Panorama failed", e)
                    withContext(Dispatchers.Main) { onError(e) }
                } finally {
                    session.close()
                }
            }
        }
    }

    /** Discards a running sweep without stitching (mode change, unbind). */
    private fun cancelPanorama() {
        if (!isPanoramaActive) return
        analysisExecutor.execute {
            panoramaSession?.close()
            panoramaSession = null
        }
    }

    /**
     * tan(FOV/2) along the sensor's long side at the current zoom, from the lens focal
     * length and physical sensor size. The native engine uses it to build the cylinder.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun panoramaTanHalfFov(): Float {
        val cam = camera ?: return DEFAULT_TAN_HALF_FOV
        return try {
            val info = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
            val focal = info.getCameraCharacteristic(
                android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )?.firstOrNull()
            val sensor = info.getCameraCharacteristic(
                android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE
            )
            val zoom = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
            if (focal == null || sensor == null || focal <= 0f) {
                DEFAULT_TAN_HALF_FOV
            } else {
                maxOf(sensor.width, sensor.height) / (2f * focal) / zoom.coerceAtLeast(0.1f)
            }
        } catch (e: Exception) {
            DEFAULT_TAN_HALF_FOV
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startRecording(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        val videoCapture = videoCapture
        if (videoCapture == null) {
            onError(IllegalStateException("Video use case not ready"))
            return
        }

        val videoValues = mediaSaver.newVideoValues()
        val outputOptions = MediaStoreOutputOptions
            .Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(videoValues)
            .apply { locationProvider()?.let { setLocation(it) } }
            .build()

        val pending = videoCapture.output.prepareRecording(context, outputOptions)
        val withAudio = currentPrefs.recordAudio && hasAudioPermission()
        if (withAudio) pending.withAudioEnabled()
        Log.i(TAG, "Recording: " + videoFormatNote())
        val stabilizer = appStabilizer
        AppStabilizerCheck.recording(true)
        val clipName = videoValues.getAsString(MediaStore.MediaColumns.DISPLAY_NAME).orEmpty()
        stabilizer?.startClip(clipName)
        val data = if (stabilizer == null) startClipData(clipName) else null
        clipData = data
        pauseWanted = false
        Log.i(TAG, "Recording at ${"%.1f".format(java.util.Locale.US, totalZoom())}x with stabilization ${stabilizationNote()}, kept for the whole clip: camera reports ${reportedStabilizationNote()}")

        val startedAt = SystemClock.elapsedRealtime()
        val framesBefore = deliveredFrames
        val recording = pending.start(mainExecutor) { recordEvent ->
            when (recordEvent) {
                is VideoRecordEvent.Start -> onSuccess()
                is VideoRecordEvent.Finalize -> {
                    stabilizer?.endClip()
                    data?.stop()
                    if (clipData === data) clipData = null
                    AppStabilizerCheck.recording(false)
                    // The zoom may have changed during the clip, which kept its stabilization.
                    checkStabilizationSoon()
                    val callback = videoCompletedCallback
                    val stopError = videoStopErrorCallback
                    videoCompletedCallback = null
                    videoStopErrorCallback = null
                    if (!recordEvent.hasError() ||
                        recordEvent.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                        recordEvent.error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
                    ) {
                        callback?.invoke(recordEvent.outputResults.outputUri.toString())
                    } else {
                        activeRecording = null
                        val cause = recordEvent.cause
                        val error = if (recordEvent.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                            val ms = SystemClock.elapsedRealtime() - startedAt
                            val frames = deliveredFrames - framesBefore
                            Log.w(TAG, "Recording: nothing saved after $ms ms, $frames camera frames")
                            Exception(com.fearmikey.camera.domain.model.EmptyRecording.message(ms, frames), cause)
                        } else {
                            cause as? Exception ?: Exception("Recording failed (${recordEvent.error})", cause)
                        }
                        // Report once: to whoever stopped the recording, else to the starter.
                        if (stopError != null) stopError(error) else onError(error)
                    }
                    // Checks again whether the app stabilizer can run, once the camera has settled.
                    appStabilizerRecheck.set(com.fearmikey.camera.domain.model.SessionGate.FRAMES)
                }
            }
        }
        activeRecording = recording
        if (withAudio) muteDuringStartChime(recording)
    }

    /**
     * What the CameraX recording is encoded with, for the log: CameraX 1.5 picks the codec itself
     * (HEVC Main10 for HLG, the camera's default recorder profile for SDR, usually H.264), and its
     * Recorder gives no access to the microphone, so Audio zoom can't apply here.
     */
    private fun videoFormatNote(): String {
        val codec = when {
            boundVideoHlg -> "HLG 10-bit, HEVC"
            currentPrefs.videoCodec == com.fearmikey.camera.domain.model.VideoCodec.HEVC ->
                "SDR, camera's default codec (HEVC set, but CameraX 1.5 has no codec choice outside HDR)"
            else -> "SDR, camera's default codec (H.264 set)"
        }
        val zoom = if (currentPrefs.audioZoom && currentPrefs.recordAudio) {
            ", audio zoom unavailable (CameraX Recorder has no microphone access)"
        } else ""
        return codec + zoom
    }

    /**
     * The start chime plays through the speaker as the recorder starts, so the mic would
     * record it. Keep the audio track muted until the chime is over, then unmute.
     */
    private fun muteDuringStartChime(recording: Recording) {
        if (startChimeAt == 0L) return
        val remaining = startChimeAt + START_CHIME_MS - SystemClock.uptimeMillis()
        if (remaining <= 0) return
        recording.mute(true)
        chimeUnmuteJob?.cancel()
        chimeUnmuteJob = scope.launch {
            delay(remaining)
            if (activeRecording === recording) recording.mute(false)
        }
    }

    override fun stopSlowMoVideo(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val recording = activeRecording ?: run {
            onError(IllegalStateException("Not recording"))
            return
        }
        videoCompletedCallback = onSuccess
        videoStopErrorCallback = onError
        chimeUnmuteJob?.cancel()
        chimeUnmuteJob = null
        // Mute first so the stop chime can't leak into the clip's last buffered audio.
        recording.mute(true)
        recording.stop()
        appStabilizer?.flush()
        activeRecording = null
    }

    /** CameraX's own PreviewView keeps running while it records. */
    override fun setRecordingPreview(target: RecordingPreviewTarget?) = Unit

    /** Slow motion is recorded by Camera2Provider. */
    override fun getSlowMotionFrameRates(): List<Int> = emptyList()

    /** Main thread: the user's last word, while the app stabilizer hands its waiting frames over first. */
    private var pauseWanted = false

    override fun pauseVideo() {
        val recording = activeRecording ?: return
        val stabilizer = appStabilizer
        if (stabilizer == null) {
            recording.pause()
            return
        }
        pauseWanted = true
        stabilizer.flush { mainExecutor.execute { if (pauseWanted && activeRecording === recording) recording.pause() } }
    }

    override fun resumeVideo() {
        pauseWanted = false
        appStabilizer?.resumeClip()
        activeRecording?.resume()
    }

    override fun captureVideoSnapshot(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        captureSinglePhoto(onSuccess, onError)
    }

    override fun updateManualConfig(config: ProConfig) {
        if (config == currentProConfig) return
        currentProConfig = config
        if (isProMode) applyProConfigLive()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    override fun getCapabilities(): CameraHardwareCapabilities? {
        val camera = camera ?: return null
        val info = camera.cameraInfo
        val zoomState = info.zoomState.value ?: return null
        val c2 = androidx.camera.camera2.interop.Camera2CameraInfo.from(info)
        val isoRange = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: android.util.Range(100, 3200)
        val shutterRange = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: android.util.Range(1_000_000L, 1_000_000_000L)
        val minFocus = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val manualSensor = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(android.hardware.camera2.CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val exposure = info.exposureState

        val minZoom = zoomState.minZoomRatio
        val maxZoom = zoomState.maxZoomRatio
        val isFront = info.lensFacing == CameraSelector.LENS_FACING_FRONT

        // Presets follow the physical lenses (e.g. .5/1/2/5 on a Pixel Pro; no 10x stop).
        // Wide selfie cameras label their full view ".7x" (labelScale 0.7) and add a "1x" crop.
        // A rear lens outside the default camera (LensSelectors): its full view reads as its
        // field of view next to the main lens ("0.6x"), with 2x of it as the second stop.
        val lensScale = LensSelectors.labelScaleOf(lastCameraSelector)?.takeIf { !isFront }
        val (presets, labelScale) = if (lensScale != null) {
            listOf(minZoom, 2f * minZoom).filter { it <= maxZoom + 0.01f } to lensScale
        } else zoomPresetCache.getOrPut(c2.cameraId) {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val scale = ZoomPresets.labelScale(manager, c2.cameraId, isFront)
            ZoomPresets.compute(manager, c2.cameraId, minZoom, maxZoom, isFront, scale) to scale
        }
        if (!isFront) {
            enhanceStopCache.getOrPut(c2.cameraId) {
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                ZoomPresets.enhanceStops(manager, c2.cameraId, presets, maxZoom)
            }
        }

        return CameraHardwareCapabilities(
            isoRange = isoRange,
            // Cap the slider at 1s: the viewfinder only shows a slow shutter's brightness
            // (ViewfinderExposure), but it stands still while the photo itself is exposed.
            shutterSpeedRange = android.util.Range(
                shutterRange.lower,
                shutterRange.upper.coerceAtMost(1_000_000_000L).coerceAtLeast(shutterRange.lower)
            ),
            minFocusDistance = minFocus,
            zoomRange = android.util.Range(minZoom, maxZoom),
            zoomPresets = presets,
            zoomLabelScale = labelScale,
            exposureRange = if (exposure.isExposureCompensationSupported) exposure.exposureCompensationRange else android.util.Range(0, 0),
            exposureStep = exposure.exposureCompensationStep.toFloat(),
            supportsManualSensor = manualSensor,
        )
    }

    override fun setProMode(enabled: Boolean) {
        if (isProMode != enabled) {
            isProMode = enabled
            applyProConfigLive()
        }
    }

    /** elapsedRealtime of the last [setZoom] (the camera thread reads it). */
    @Volatile private var lastZoomChangeMs = 0L

    /**
     * Any thread: while recording it comes from RecordingZoom's. Each CameraX call rebuilds the
     * repeating request and replaces the running one (with CONTROL_SETTINGS_OVERRIDE_ZOOM set
     * where the camera has it); the camera takes the newest for its next frame. [zoomQueue] keeps
     * a slow camera thread from piling up old ratios.
     */
    override fun setZoom(ratio: Float) {
        zoomRatio = ratio
        lastZoomChangeMs = android.os.SystemClock.elapsedRealtime()
        zoomQueue.offer(hardwareZoom(), SystemClock.elapsedRealtime())
        if (activeRecording == null && currentMode == CameraMode.VIDEO) checkStabilizationSoon()
    }

    /** CameraX's camera thread handles one zoom at a time: only the newest waits for it. */
    private val zoomQueue = LatestOnlyQueue<Float> { hardware, done ->
        val control = camera?.cameraControl
        if (control == null) {
            done()
        } else {
            zoomTrace?.requested(sensorClockNanos(), hardware)
            // Completes when a newer ratio replaces it on the camera thread, or a frame shows it.
            control.setZoomRatio(hardware).addListener(done, { it.run() })
        }
    }

    /** The zoom move being logged; kept after it ends until its last zoom comes out of the camera. */
    @Volatile private var zoomTrace: ZoomTrace? = null

    /** The bound camera stamps its frames with elapsedRealtimeNanos (else with nanoTime). Set per bind. */
    @Volatile private var sensorClockIsRealtime = true

    private fun sensorClockNanos(): Long =
        if (sensorClockIsRealtime) SystemClock.elapsedRealtimeNanos() else System.nanoTime()

    override fun setZoomMoving(moving: Boolean) {
        if (moving) {
            zoomTrace?.let(::logZoomTrace)
            zoomTrace = ZoomTrace(sensorClockNanos())
        } else {
            zoomTrace?.end(sensorClockNanos(), hardwareZoom())
        }
    }

    private fun logZoomTrace(trace: ZoomTrace) {
        zoomTrace = null
        Log.i("RecordingZoom", "Zoom move: ${trace.summary()}; stabilization ${reportedStabilizationNote()}")
    }

    /** Camera thread, every preview frame: feeds the running [zoomTrace], and logs it once it is complete. */
    private fun traceZoom(request: android.hardware.camera2.CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
        val trace = zoomTrace ?: return
        val applied = result[android.hardware.camera2.CaptureResult.CONTROL_ZOOM_RATIO] ?: return
        val complete = trace.frame(
            ZoomTrace.Frame(
                sensorNanos = result[android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP] ?: return,
                requested = request[android.hardware.camera2.CaptureRequest.CONTROL_ZOOM_RATIO] ?: applied,
                applied = applied,
                lens = result[android.hardware.camera2.CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID],
                exposureNanos = result[android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME],
                overridden = android.os.Build.VERSION.SDK_INT >= 34 &&
                    result[android.hardware.camera2.CaptureResult.CONTROL_SETTINGS_OVERRIDE] ==
                    android.hardware.camera2.CameraMetadata.CONTROL_SETTINGS_OVERRIDE_ZOOM,
            )
        )
        if (complete) logZoomTrace(trace)
    }

    /** Stabilization modes of the last capture result: electronic, optical. */
    @Volatile private var reportedStabilization: Pair<Int?, Int?> = null to null

    private fun reportedStabilizationNote(): String =
        reportedStabilization.let { VideoStabilizationPolicy.describeReported(it.first, it.second) }

    /** Camera thread, every preview frame. Changes during a recording are logged (e.g. another lens). */
    private fun trackStabilization(result: android.hardware.camera2.TotalCaptureResult) {
        stabilizationSwitch?.let { s ->
            result[android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP]?.let { t ->
                if (s.lastFrameNanos != 0L) s.longestGapNanos = maxOf(s.longestGapNanos, t - s.lastFrameNanos)
                s.lastFrameNanos = t
            }
            if (SystemClock.elapsedRealtime() - s.atMs > 1500) {
                stabilizationSwitch = null
                Log.i(
                    TAG,
                    "Stabilization switch before recording: the camera reported it after ${s.reportedAfterMs ?: "more than 1500"} ms, " +
                        "longest gap between frames ${s.longestGapNanos / 1_000_000} ms; now ${reportedStabilizationNote()}",
                )
            }
        }
        val now = result[android.hardware.camera2.CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE] to
            result[android.hardware.camera2.CaptureResult.LENS_OPTICAL_STABILIZATION_MODE]
        if (now == reportedStabilization) return
        reportedStabilization = now
        stabilizationSwitch?.let { it.reportedAfterMs = it.reportedAfterMs ?: (SystemClock.elapsedRealtime() - it.atMs) }
        if (activeRecording != null) Log.i(TAG, "Stabilization changed while recording: camera reports ${reportedStabilizationNote()}")
    }

    /** The camera's own maximum zoom (CameraX maxZoomRatio), or 0 while unknown. */
    private fun maxHardwareZoom(): Float = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 0f

    /** [zoomRatio] up to the camera's maximum: past it Photo crops (ExtendedZoom). */
    private fun hardwareZoom(): Float = ExtendedZoom.hardwareRatio(zoomRatio, maxHardwareZoom())

    /** The center crop on top of the camera's zoom (1 = none), read at the shutter. */
    private fun extraCrop(): Float = ExtendedZoom.extraCrop(zoomRatio, maxHardwareZoom())

    override fun setFlashMode(flashMode: FlashMode) {
        imageCapture?.flashMode = flashMode.toCameraX()
    }

    override fun setTorchEnabled(enabled: Boolean) {
        torchOn = enabled
        val cam = camera ?: return
        cam.cameraControl.enableTorch(enabled)
        // The torch switches the boost off (CameraX: the last one set wins).
        if (enabled) lowLightBoostOn = false else applyLowLightBoost(cam)
    }

    override fun playShutterSound() {
        if (currentPrefs.cameraSounds) actionSound.play(MediaActionSound.SHUTTER_CLICK)
    }

    override fun playTimerTickSound() {
        if (currentPrefs.cameraSounds) actionSound.play(MediaActionSound.FOCUS_COMPLETE)
    }

    override fun playStartRecordingSound() {
        if (currentPrefs.cameraSounds) {
            actionSound.play(MediaActionSound.START_VIDEO_RECORDING)
            startChimeAt = SystemClock.uptimeMillis()
        }
    }

    override fun playStopRecordingSound() {
        if (currentPrefs.cameraSounds) actionSound.play(MediaActionSound.STOP_VIDEO_RECORDING)
    }

    override fun setGestureTriggerEnabled(enabled: Boolean) {
        if (gestureTriggerEnabled != enabled) {
            gestureTriggerEnabled = enabled
            rebind()
        }
    }

    override fun setOnGestureListener(listener: (GestureResult) -> Unit) {
        this.gestureListener = listener
    }

    override fun setOnPanoramaProgressListener(listener: (PanoramaProgress) -> Unit) {
        this.panoramaProgressListener = listener
    }

    /**
     * Extra clockwise rotation that turns the (portrait-upright) analysis frame upright in the
     * world when the phone is held sideways (the analysis stream keeps the portrait UI's
     * rotation; the palm timer and Portrait's face tracking need people upright). Same relation
     * CameraX uses for target rotations: back camera -surface degrees, front camera +surface degrees.
     */
    private fun analysisDeviceRotation(): Int {
        val degrees = when (targetRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (isFrontCamera) degrees else (360 - degrees) % 360
    }

    override fun setTargetRotation(rotation: Int) {
        if (rotation == targetRotation) return
        targetRotation = rotation
        imageCapture?.targetRotation = rotation
        // A running recording keeps its orientation; the next one picks this up.
        if (activeRecording == null) videoCapture?.targetRotation = rotation
    }

    override fun setOnCameraReadyListener(listener: () -> Unit) {
        cameraReadyListener = listener
    }

    override fun setOnFocusReleasedListener(listener: () -> Unit) {
        focusReleasedListener = listener
    }

    override fun setOnLowLightListener(listener: (Boolean) -> Unit) {
        lowLightListener = listener
    }

    // CameraX captures are single-frame (multi-frame pipelines run in Camera2Provider).
    override fun setOnCaptureProgressListener(listener: (Float) -> Unit) = Unit
    /** Hold-still captures run in Camera2Provider. */
    override fun expectHold(touchNs: Long): com.fearmikey.camera.domain.model.CaptureStage? = null
    override fun setOnCaptureStageListener(listener: (com.fearmikey.camera.domain.model.CaptureStage) -> Unit) = Unit
    override fun setOnNightPreviewListener(isShown: () -> Boolean, listener: (android.graphics.Bitmap) -> Unit) = Unit
    override fun finishCaptureEarly() = Unit

    override fun setOnCodeScanListener(listener: (CodeScanFrame) -> Unit) {
        codeScanListener = listener
    }

    override fun setOnPortraitFacesListener(listener: (PortraitFaceFrame) -> Unit) {
        portraitFacesListener = listener
    }

    override fun setOnSensorFacesListener(listener: (com.fearmikey.camera.data.engine.analysis.SensorFaces) -> Unit) {
        sensorFacesListener = listener
    }

    override fun setOnDocumentListener(listener: (DocumentFrame) -> Unit) {
        documentListener = listener
    }

    override fun captureDocument(onCaptured: (Bitmap, FloatArray?) -> Unit, onError: (Exception) -> Unit) {
        if (currentMode != CameraMode.SCAN) {
            onError(IllegalStateException("Not in Scan mode"))
            return
        }
        captureUprightBitmap(onBitmap = { bitmap ->
            // The still is sharper and larger than the live frames: find the outline again on it.
            val corners = DocumentScanner.detect(bitmap)
            Log.i(TAG, "Scan: ${bitmap.width}x${bitmap.height}, document ${if (corners != null) "found" else "not found"}")
            withContext(Dispatchers.Main) { onCaptured(bitmap, corners) }
        }, onError = onError, maxPixels = SCAN_MAX_PIXELS)
    }

    override fun saveDocument(page: Bitmap, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val location = locationProvider()
        scope.launch(Dispatchers.IO) {
            val uri = try {
                mediaSaver.saveJpeg(page, "SCAN", location)
            } catch (e: Exception) {
                Log.e(TAG, "Saving the scan failed", e)
                null
            }
            withContext(Dispatchers.Main) {
                if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save the scan"))
            }
        }
    }

    override fun setOnCaptureHandedOffListener(listener: () -> Unit) {
        captureHandedOffListener = listener
    }

    /** Whether the selected camera offers the FACE_PRIORITY scene mode (cached per selector). */
    private fun supportsFacePriority(): Boolean {
        val selector = lastCameraSelector ?: return false
        facePriorityCache[selector]?.let { return it }
        val supported = try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val facing = if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) {
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            } else {
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            }
            (LensSelectors.idOf(selector)?.let { manager.getCameraCharacteristics(it) }
                ?: manager.cameraIdList.map { manager.getCameraCharacteristics(it) }
                    .firstOrNull { it[android.hardware.camera2.CameraCharacteristics.LENS_FACING] == facing })
                ?.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?.contains(android.hardware.camera2.CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY) == true
        } catch (e: Exception) {
            false
        }
        facePriorityCache[selector] = supported
        return supported
    }

    private val facePriorityCache = HashMap<CameraSelector, Boolean>()

    /**
     * Preview capture results drive the long-press focus lock ([trackPinnedFocus], every
     * camera) and the low-light state (Night chip and Auto Night). Low light is evaluated for
     * the rear camera ([monitor], independent of the mode, so the Preview can be kept across
     * mode switches) and only while in PHOTO. A change needs two agreeing evaluations in a row,
     * so AE settling after a rebind doesn't flip it.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun attachSceneMonitor(builder: Preview.Builder, monitor: Boolean) {
        val extender = Camera2Interop.Extender(builder)
        if (!monitor && isLowLight) {
            isLowLight = false
            mainExecutor.execute { lowLightListener?.invoke(false) }
        }
        viewfinderMetered = null
        viewfinderLens = null
        val settling = AeSettling()
        extender.setSessionCaptureCallback(object : android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: android.hardware.camera2.CameraCaptureSession,
                request: android.hardware.camera2.CaptureRequest,
                result: android.hardware.camera2.TotalCaptureResult
            ) {
                deliveredFrames++
                viewfinderMetered = settling.settled(result)
                if (sessionGate.frame(session) || appStabilizerRecheckDue()) mainExecutor.execute(::onSessionReady)
                trackPinnedFocus(result)
                val focus = NightFocusReader.read(result)
                viewfinderLens = focus.lens
                if (focus.state == NightFocus.State.FOCUSED) viewfinderFocus = focus
                trackStabilization(result)
                traceZoom(request, result)
                sensorFaces.onResult(result, boundPreview, isFrontCamera)?.let { f -> mainExecutor.execute { sensorFacesListener?.invoke(f) } }
                if (currentMode == CameraMode.PORTRAIT) logPortraitLens(result)
                result[android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY]?.let { iso ->
                    val gain = result[android.hardware.camera2.CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
                    previewIso = iso * gain.coerceAtLeast(100) / 100
                }
                appStabilizer?.onResult(request, result)
                clipData?.onResult(request, result)
                trackVideoLowLight(result)
                if (!monitor || currentMode != CameraMode.PHOTO) return
                if (++lowLightFrameCounter % 15 != 0) return
                val exposure = result[android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME] ?: return
                val iso = result[android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY] ?: return
                // Post-RAW digital gain that AE adds in the dark (100 = none).
                val boost = result[android.hardware.camera2.CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
                // Exposure "cost" in ISO-seconds; hysteresis avoids flicker at the threshold.
                val cost = exposure / 1e9 * iso * boost.coerceAtLeast(100) / 100.0
                val dark = if (isLowLight) cost > LOW_LIGHT_EXIT else cost > LOW_LIGHT_ENTER
                if (dark == isLowLight) {
                    lowLightPending = 0
                } else if (++lowLightPending >= 2) {
                    lowLightPending = 0
                    isLowLight = dark
                    mainExecutor.execute { lowLightListener?.invoke(dark) }
                }
            }
        })
    }

    /** Optimize FPS state for Video (camera thread updates, main thread reads and resets). */
    private val lowLightFps = LowLightFps()
    private var videoLowLightFrameCounter = 0

    /**
     * Optimize FPS: every 15th viewfinder result in Video (while 60 fps and the setting are on)
     * feeds [lowLightFps]; a change re-applies the live request options, i.e. the AE fps range,
     * which also works during a recording (the file gets a variable frame rate, like Pixel's).
     * Runs on the camera's callback thread.
     */
    private fun trackVideoLowLight(result: android.hardware.camera2.TotalCaptureResult) {
        if (currentMode != CameraMode.VIDEO ||
            !LowLightFps.applies(currentPrefs.videoFrameRate.fps, currentPrefs.optimizeFps)
        ) return
        if (++videoLowLightFrameCounter % 15 != 0) return
        // Mid-zoom the camera changes lenses, and exposure with them: judge the light afterwards,
        // so the frame rate doesn't change in the middle of the move.
        if (!LowLightFps.zoomSettled(android.os.SystemClock.elapsedRealtime(), lastZoomChangeMs)) return
        val exposure = result[android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME] ?: return
        val iso = result[android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY] ?: return
        val boost = result[android.hardware.camera2.CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
        val changed = synchronized(lowLightFps) { lowLightFps.update(exposure, iso, boost) }
        if (changed) {
            val dark = lowLightFps.throttled
            Log.i(TAG, "Optimize FPS: ${if (dark) "low light, 60 -> 30 fps" else "light again, back to 60 fps"} " +
                "(exposure $exposure ns, ISO $iso, boost $boost)")
            mainExecutor.execute { applyProConfigLive() }
        }
    }

    /** The Video fps decision last logged (reset on every bind, so each bind logs it once). */
    private var lastFpsChoice: VideoStreamPolicy.Choice? = null

    /**
     * Slowest minimum frame duration of the bound Video streams (preview + recorder), from the
     * stream configuration map; null when unknown or no CameraX recorder is bound. Set per bind.
     */
    private var streamMinFrameDurationNs: Long? = null

    /** AE target fps ranges per camera id (characteristics never change). */
    private val aeFpsRangeCache = HashMap<String, List<VideoStreamPolicy.FpsRange>>()

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun aeFpsRanges(cam: Camera): List<VideoStreamPolicy.FpsRange> = try {
        val info = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
        aeFpsRangeCache.getOrPut(info.cameraId) {
            info.getCameraCharacteristic(
                android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
            )?.map { VideoStreamPolicy.FpsRange(it.lower, it.upper) }.orEmpty()
                .also { Log.i(TAG, "Camera ${info.cameraId} AE fps ranges: $it") }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read AE fps ranges: ${e.message}")
        emptyList()
    }

    /**
     * The longest of the bound preview's and recorder's minimum frame durations: the session can
     * run no faster than its slowest repeating stream (ImageCapture only shoots single requests).
     * The recorder size is what the QualitySelector resolves to on this camera (CameraX 1.3 has no
     * public resolved size for VideoCapture).
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun videoStreamMinFrameDurationNs(
        cam: Camera,
        preview: Preview,
        resolution: com.fearmikey.camera.domain.model.VideoResolution,
        dynamicRange: androidx.camera.core.DynamicRange = androidx.camera.core.DynamicRange.SDR,
    ): Long? = try {
        val map = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
            .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val caps = Recorder.getVideoCapabilities(cam.cameraInfo)
        val qualities = caps.getSupportedQualities(dynamicRange)
        val byPolicy = mapOf(
            VideoStreamPolicy.RecorderQuality.UHD to Quality.UHD,
            VideoStreamPolicy.RecorderQuality.FHD to Quality.FHD,
            VideoStreamPolicy.RecorderQuality.HD to Quality.HD,
            VideoStreamPolicy.RecorderQuality.SD to Quality.SD,
        )
        val supported = byPolicy.filterValues { it in qualities }.keys
        val recorderSize = VideoStreamPolicy.recorderQuality(resolution, supported)
            ?.let { QualitySelector.getResolution(cam.cameraInfo, byPolicy.getValue(it)) }
        fun minFrame(klass: Class<*>, size: android.util.Size?): Long? {
            if (map == null || size == null) return null
            val listed = map.getOutputSizes(klass)?.toList().orEmpty()
            val match = listOf(size, android.util.Size(size.height, size.width)).firstOrNull { it in listed }
                ?: return null
            return map.getOutputMinFrameDuration(klass, match).takeIf { it > 0 }
        }
        val recorderNs = minFrame(android.media.MediaRecorder::class.java, recorderSize)
        val previewSize = preview.resolutionInfo?.resolution
        val previewNs = minFrame(android.graphics.SurfaceTexture::class.java, previewSize)
        Log.i(TAG, "Video streams: recorder $recorderSize ($recorderNs ns), preview $previewSize ($previewNs ns)")
        listOfNotNull(recorderNs, previewNs).maxOrNull()
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read the video stream frame durations: ${e.message}")
        null
    }

    override fun setExposureCompensation(index: Int) {
        exposureIndex = index
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val range = state.exposureCompensationRange
        cam.cameraControl.setExposureCompensationIndex(index.coerceIn(range.lower, range.upper))
    }

    override fun focusAt(x: Float, y: Float, lock: Boolean, onComplete: (Boolean) -> Unit) {
        val camera = camera ?: return

        // The viewfinder maps normalized coordinates through PreviewView's factory (handles
        // crop and rotation). Its factory takes view pixels, so passing 0..1 straight into it
        // used to meter the top-left corner. Fallback: normalized surface coordinates.
        val size = TAP_METERING_SIZE
        val point = meteringPointProvider?.invoke(x, y, size)
            ?: SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(x, y, size)

        // Replaces whatever was held, including a long-press lock's frozen exposure.
        resetFocusHold()
        val request = focusRequest
        focusHeld = true
        focusPoint = PointF(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))

        // Fixed-focus cameras (most selfie cameras) only meter the spot: there is no scan to fail.
        val hasAutofocus = camera.cameraInfo.isFocusMeteringSupported(
            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF).build()
        )
        // AF and AE on the tapped spot (a dark subject is exposed for, which also gives AF
        // more contrast). Held until the phone moves (CameraViewModel), a new tap or cancelFocus.
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        )
            .disableAutoCancel()
            .build()

        val future = camera.cameraControl.startFocusAndMetering(action)
        future.addListener({
            // Replaced by a newer tap, cancelled or the session restarted: CameraX fails the old
            // future, which must not be reported as a failed scan of the new request.
            if (request != focusRequest) return@addListener
            val focused = !hasAutofocus || try {
                future.get().isFocusSuccessful
            } catch (e: Exception) {
                false
            }
            if (!focused) {
                meterOnly(camera, point)
            } else if (lock) {
                pinFocus(request)
            }
            onComplete(focused)
        }, mainExecutor)
    }

    /**
     * After a failed scan AUTO mode would leave the lens wherever the scan gave up (a blurry
     * viewfinder until the next tap): keep exposure on the spot and hand the lens back to
     * continuous autofocus. Tapping the sky to expose for it ends up here.
     */
    private fun meterOnly(camera: Camera, point: androidx.camera.core.MeteringPoint) {
        if (camera !== this.camera) return
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        )
            .disableAutoCancel()
            .build()
        if (camera.cameraInfo.isFocusMeteringSupported(action)) {
            camera.cameraControl.startFocusAndMetering(action)
        } else {
            camera.cameraControl.cancelFocusAndMetering()
        }
    }

    /**
     * Long-press lock, once the lens has locked: the preview capture callback now tracks the
     * lens position and freezes exposure when AE has settled on the spot (or after
     * [AE_SETTLE_TIMEOUT_MS], e.g. a flickering scene that never reports converged).
     */
    private fun pinFocus(request: Int) {
        pinnedFocusDistance = null
        focusPinned = true
        aeLockPending = true
        aeLockTimeout = scope.launch {
            delay(AE_SETTLE_TIMEOUT_MS)
            lockExposure(request)
        }
    }

    /**
     * Camera thread, Portrait's preview frames: logs where the lens is focused (diopters) and
     * the autofocus state when either changes, at most every [LENS_LOG_MIN_MS]. A subject that
     * goes soft in the viewfinder is then either the lens (this line moves) or the blur
     * overlay (PortraitFaceAnalyzer's "Overlay:" lines).
     */
    private fun logPortraitLens(result: android.hardware.camera2.TotalCaptureResult) {
        val distance = result[android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE] ?: return
        val state = result[android.hardware.camera2.CaptureResult.CONTROL_AF_STATE] ?: -1
        val moved = kotlin.math.abs(distance - lensLogDistance) > 0.03f * maxOf(lensLogDistance, 0.5f)
        if (state == lensLogState && !moved) return
        val now = SystemClock.elapsedRealtime()
        if (now - lensLogAtMs < LENS_LOG_MIN_MS) return
        lensLogAtMs = now
        lensLogDistance = distance
        lensLogState = state
        val name = when (state) {
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_INACTIVE -> "inactive"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "scanning"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "focused"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "unfocused"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "scanning (tap)"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "locked"
            android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "locked, not focused"
            else -> "state $state"
        }
        Log.i(TAG, "Portrait lens: %.2f dpt (%.0f cm), autofocus %s".format(distance, if (distance > 0f) 100f / distance else 0f, name))
    }

    /** Camera thread, every preview frame. */
    private fun trackPinnedFocus(result: android.hardware.camera2.TotalCaptureResult) {
        if (!focusPinned) {
            aeSettledFrames = 0
            return
        }
        result[android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE]?.let { pinnedFocusDistance = it }
        if (!aeLockPending) return
        val ae = result[android.hardware.camera2.CaptureResult.CONTROL_AE_STATE]
        val settled = ae == null ||
            ae == android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            ae == android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        // A few frames in a row: the first one can still report the exposure from before the tap.
        aeSettledFrames = if (settled) aeSettledFrames + 1 else 0
        if (aeSettledFrames >= AE_SETTLED_FRAMES) {
            aeLockPending = false
            val request = focusRequest
            mainExecutor.execute { lockExposure(request) }
        }
    }

    private fun lockExposure(request: Int) {
        if (request != focusRequest || !focusPinned || aeLocked) return
        aeLockPending = false
        aeLockTimeout?.cancel()
        aeLockTimeout = null
        aeLocked = true
        applyProConfigLive()
    }

    /**
     * Lens position (diopters) of an active long-press lock, for captures that leave CameraX
     * (HybridCaptureEngine hands it to Camera2Provider); null without a lock.
     */
    fun lockedFocusDistance(): Float? = if (focusPinned) pinnedFocusDistance else null

    /** The last time the viewfinder was in focus, for a Night burst whose own autofocus finds nothing (NightFocus). */
    fun viewfinderFocus(): NightFocus.Reading? = viewfinderFocus

    /**
     * Forgets what a tap or long-press held, drops its pending result and unfreezes exposure.
     * CameraX's own focus/metering state is the caller's business.
     */
    private fun resetFocusHold() {
        focusRequest++
        focusHeld = false
        focusPoint = null
        focusPinned = false
        pinnedFocusDistance = null
        aeLockPending = false
        aeLockTimeout?.cancel()
        aeLockTimeout = null
        if (aeLocked) {
            aeLocked = false
            applyProConfigLive()
        }
    }

    override fun cancelFocus() {
        resetFocusHold()
        camera?.cameraControl?.cancelFocusAndMetering()
    }

    override fun setViewfinderAspectRatio(widthOverHeight: Float) {
        if (widthOverHeight <= 0f || widthOverHeight == viewfinderWOverH) return
        viewfinderWOverH = widthOverHeight
        applyCropAspect()
    }

    /**
     * Long/short crop that makes a photo match the viewfinder, or null when the capture stream
     * already has its shape: only the full-screen viewfinder crops (the 4:3 stream).
     */
    private fun photoCropAspect(): Float? =
        if (currentPrefs.aspectRatio == DomainAspectRatio.RATIO_FULL) {
            FrameGeometry.photoAspect(currentPrefs.aspectRatio, viewfinderWOverH)
        } else null

    /**
     * Crops photos saved by CameraX to the viewfinder. The ratio is given in the target
     * rotation's orientation (CameraX swaps it itself on later setTargetRotation calls). A new
     * ImageCapture (every bind, including a ratio change) starts uncropped.
     */
    private fun applyCropAspect() {
        val capture = imageCapture ?: return
        val aspect = photoCropAspect() ?: return
        val long = (aspect * CROP_RATIO_SCALE).roundToInt()
        val landscape = capture.targetRotation == Surface.ROTATION_90 || capture.targetRotation == Surface.ROTATION_270
        capture.setCropAspectRatio(
            if (landscape) android.util.Rational(long, CROP_RATIO_SCALE) else android.util.Rational(CROP_RATIO_SCALE, long)
        )
    }

    /**
     * Center-crops an upright [bitmap] to the viewfinder (in-memory captures ignore the crop rect).
     * Zoom past the camera's maximum ([extra] > 1, ExtendedZoom) crops further and scales the
     * crop back to the viewfinder crop's size in the same pass, like the camera's digital zoom.
     */
    private fun cropToViewfinder(bitmap: Bitmap, extra: Float = 1f): Bitmap {
        val aspect = photoCropAspect()
        val view = aspect?.let { FrameGeometry.centerCrop(bitmap.width, bitmap.height, it) }
            ?: FrameGeometry.Box(0, 0, bitmap.width, bitmap.height)
        val box = ExtendedZoom.cropBox(view, extra)
        if (box.width == bitmap.width && box.height == bitmap.height) return bitmap
        val matrix = if (box.width != view.width) {
            Matrix().apply { setScale(view.width.toFloat() / box.width, view.height.toFloat() / box.height) }
        } else null
        // Ultra HDR: the 12 MP photo carries its gain map through the crop.
        return ImageTags.transformed(bitmap, box.left, box.top, box.width, box.height, matrix, matrix != null).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    override fun unbind() {
        cameraProvider?.unbindAll()
        letGoOfAppStabilizer()
        observedCameraInfo?.cameraState?.removeObserver(cameraOpenObserver)
        observedCameraInfo = null
        camera = null
        boundSpec = null
        boundPreview = null
        boundUseCases = emptyList()
        portraitAnalyzer?.close()
        portraitAnalyzer = null
        cancelPanorama()
    }

    private fun captureSinglePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val capture = imageCapture ?: run {
            setShutterDone()
            onError(IllegalStateException("Camera not ready"))
            return
        }

        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = currentPrefs.mirrorSelfies && isFrontCamera
            location = locationProvider()
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            mediaSaver.newPhotoValues()
        ).setMetadata(metadata).build()

        capture.takePicture(
            outputOptions,
            mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    setShutterDone()
                    val uri = outputFileResults.savedUri
                    if (uri != null) onSuccess(uri.toString()) else onError(Exception("Image was not saved"))
                }

                override fun onError(exception: ImageCaptureException) {
                    setShutterDone()
                    onError(exception)
                }
            }
        )
    }

    /**
     * Full-resolution shot past the camera's maximum zoom (ExtendedZoom): CameraX can't crop a
     * photo it writes itself, so this one is taken in memory, only the [extra] center crop of
     * the JPEG is decoded (a few MP instead of a 50 MP frame), and it is scaled to the
     * viewfinder crop's size, at most [EXTENDED_ZOOM_MAX_PIXELS] (it holds no more detail).
     */
    private fun captureExtendedZoomPhoto(extra: Float, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val capture = imageCapture ?: run {
            setShutterDone()
            onError(IllegalStateException("Camera not ready"))
            return
        }
        val location = locationProvider()
        capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                setShutterDone()
                scope.launch(Dispatchers.Default) {
                    try {
                        val photo = try { decodeExtendedZoomCrop(image, extra) } finally { image.close() }
                        val uri = mediaSaver.saveJpeg(photo, "IMG", location)
                        photo.recycle()
                        withContext(Dispatchers.Main) {
                            if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Extended zoom capture failed", e)
                        withContext(Dispatchers.Main) { onError(e) }
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                setShutterDone()
                onError(exception)
            }
        })
    }

    /** The upright [extra] crop of [image] (see [captureExtendedZoomPhoto]); the caller closes it. */
    private fun decodeExtendedZoomCrop(image: ImageProxy, extra: Float): Bitmap {
        val rotation = image.imageInfo.rotationDegrees
        // A centered crop of the stored frame is the same centered crop once it is upright.
        val view = photoCropAspect()?.let { FrameGeometry.centerCrop(image.width, image.height, it) }
            ?: FrameGeometry.Box(0, 0, image.width, image.height)
        val box = ExtendedZoom.cropBox(view, extra)
        // JPEG or Ultra HDR's JPEG_R (the region decoder keeps its gain map on Android 14+, and
        // the scale/rotate below carries it).
        val crop = if (PhotoColor.isJpegFormat(image.format)) {
            val buffer = image.planes[0].buffer.duplicate().apply { rewind() }
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val region = android.graphics.Rect(box.left, box.top, box.left + box.width, box.top + box.height)
            android.graphics.BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
                .run { try { decodeRegion(region, null) } finally { recycle() } }
                ?.let { ImageTags.normalizeDecoded(it) }
                ?.also { Log.i(TAG, "Extended zoom crop: ${ImageTags.describe(it)}") }
                ?: throw Exception("Could not decode the photo")
        } else {
            val raw = image.toBitmap()
            Bitmap.createBitmap(raw, box.left, box.top, box.width, box.height).also { if (it !== raw) raw.recycle() }
        }
        val cropPixels = crop.width.toDouble() * crop.height
        val scale = minOf(
            view.width.toDouble() / crop.width,
            kotlin.math.sqrt(EXTENDED_ZOOM_MAX_PIXELS / cropPixels),
        ).toFloat().coerceAtLeast(1f)
        if (scale == 1f && rotation == 0) return crop
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(rotation.toFloat())
        }
        return ImageTags.transformed(crop, 0, 0, crop.width, crop.height, matrix, true)
            .also { if (it !== crop) crop.recycle() }
    }

    /**
     * Captures in memory, decodes, and returns an upright bitmap (mirrored for selfies if
     * requested), downscaled in the same pass to at most [maxPixels]. The frame stays open until
     * the bitmap is ready, so that a shot without enough memory still has its JPEG.
     */
    private fun captureUprightBitmap(
        onBitmap: suspend (Bitmap) -> Unit,
        onError: (Exception) -> Unit,
        maxPixels: Long = Long.MAX_VALUE,
        /** Memory ran out before the bitmap was ready: saves the camera's JPEG instead. Null = the shot fails. */
        onOutOfMemory: (suspend (ImageProxy) -> Unit)? = null,
    ) {
        val capture = imageCapture ?: run {
            setShutterDone()
            onError(IllegalStateException("Camera not ready"))
            return
        }
        val mirror = currentPrefs.mirrorSelfies && isFrontCamera
        capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                setShutterDone()
                scope.launch(Dispatchers.Default) {
                    val ready = try {
                        val raw = image.toBitmap()
                        val rotation = image.imageInfo.rotationDegrees
                        val pixels = raw.width.toLong() * raw.height
                        val scale = if (pixels > maxPixels) {
                            kotlin.math.sqrt(maxPixels.toDouble() / pixels).toFloat()
                        } else 1f
                        val upright = if (rotation != 0 || mirror || scale < 1f) {
                            val matrix = Matrix().apply {
                                postScale(scale, scale)
                                postRotate(rotation.toFloat())
                                if (mirror) postScale(-1f, 1f)
                            }
                            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                                .also { if (it !== raw) raw.recycle() }
                        } else raw
                        cropToViewfinder(upright)
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { onError(e) }
                        null
                    } catch (e: OutOfMemoryError) {
                        Log.e(TAG, "No memory to decode the photo", e)
                        if (onOutOfMemory != null) onOutOfMemory(image)
                        else withContext(Dispatchers.Main) { onError(Exception("Not enough memory", e)) }
                        null
                    } finally {
                        image.close()
                    }
                    try {
                        if (ready != null) onBitmap(ready)
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { onError(e) }
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                setShutterDone()
                onError(exception)
            }
        })
    }

    private fun capturePortrait(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val location = locationProvider()
        val strength = PortraitAperture.blurStrength(currentPrefs.portraitAperture)
        val keepOriginal = currentPrefs.portraitKeepOriginal
        val saveDepth = com.fearmikey.camera.domain.model.UnderwaterColor.savesPortraitDepth(
            currentPrefs.portraitSaveDepthActive, currentPrefs.underwater, underwaterInCamera(),
        )
        val depthLevel = currentPrefs.limits.portraitDepth
        // How the viewfinder's live blur was keeping up when the shutter was pressed.
        val liveBlurTiming = portraitAnalyzer?.timingNote
        // A held tap picks the subject when there is no face (a pet beside the middle of the frame).
        val tapped = focusPoint?.let { viewfinderToPhoto(it) }
        // Both photos are dated to the shutter, not to when the queue gets to them: dated by save
        // time, one shot's blurred photo and the next shot's original could share a second and
        // the gallery would split the pairs.
        val shutterAt = System.currentTimeMillis()
        captureUprightBitmap(onBitmap = { bitmap ->
            // The frame is in memory, so the camera and the shutter are free again: the photo is
            // blurred and saved behind the next shots, one at a time. Each waiting photo holds
            // its full-size bitmap, so past a couple of them the shutter stays busy instead.
            val handOff = pendingPortraits.incrementAndGet() <= PORTRAIT_MAX_PENDING
            // Until it is saved the photo exists only in memory: hold the process, so leaving
            // the app (or swiping it away) right after the shot doesn't lose it.
            val appContext = context.applicationContext
            com.fearmikey.camera.BackgroundSaveService.acquire(appContext)
            // Also while it waits for the photo before it.
            PortraitNetworks.shotStarted()
            if (handOff) withContext(Dispatchers.Main) { captureHandedOffListener?.invoke() }
            val uri = try {
                portraitQueue.withLock {
                    // Both photos record the faces and strength used (PortraitSegmenter.captureNote),
                    // so the original can be re-run through the pipeline off the device.
                    val faces = processor.findPortraitFaces(bitmap)
                    // The blurred shot is dated 1 ms after the original so it is the newest
                    // (thumbnail) item of the pair.
                    if (keepOriginal) {
                        mediaSaver.saveJpeg(
                            bitmap, "PORTRAIT_ORIGINAL", location,
                            userComment = PortraitSegmenter.captureNote(faces, strength, focus = tapped),
                            takenAt = shutterAt,
                        )
                    }
                    // "Editable blur": the unblurred photo goes into the depth photo,
                    // so it is encoded before the blur (which works on the bitmap in place).
                    val originalJpeg = if (saveDepth) {
                        try {
                            jpegBytes(bitmap, DEPTH_ORIGINAL_QUALITY)
                        } catch (e: OutOfMemoryError) {
                            Log.w(TAG, "Portrait depth: no memory for the photo without blur", e)
                            null
                        }
                    } else null
                    val depthBuffer = if (saveDepth) {
                        val (w, h) = DynamicDepth.depthSize(bitmap.width, bitmap.height)
                        PortraitSegmenter.DepthBuffer(w, h)
                    } else null
                    val started = SystemClock.elapsedRealtime()
                    val result = processor.processPortrait(bitmap, faces, strength, tapped, depthBuffer, depthLevel)
                    val portrait = result.bitmap
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val depth = depthBuffer?.let {
                        try {
                            depthAttachment(it, originalJpeg)
                        } catch (e: OutOfMemoryError) {
                            Log.w(TAG, "Portrait depth: no memory for the depth map", e)
                            null
                        }
                    }
                    Log.i(
                        TAG,
                        "Portrait: ${faces.size} face(s), ${result.segmentation.tag} mask, " +
                            "${if (result.graded) "graded" else "uniform"} blur, " +
                            "${bitmap.width}x${bitmap.height}, $elapsed ms"
                    )
                    val saved = mediaSaver.saveJpeg(
                        portrait, "PORTRAIT", location,
                        userComment = PortraitSegmenter.captureNote(
                            faces, strength, elapsed, result, liveBlurTiming, focus = tapped
                        ),
                        takenAt = shutterAt + 1,
                        depth = depth,
                        type = com.fearmikey.camera.domain.model.PhotoType.PORTRAIT,
                    )
                    if (portrait !== bitmap) bitmap.recycle()
                    portrait.recycle()
                    saved
                }
            } finally {
                pendingPortraits.decrementAndGet()
                PortraitNetworks.shotDone()
                com.fearmikey.camera.BackgroundSaveService.release(appContext)
            }
            withContext(Dispatchers.Main) {
                if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save portrait"))
            }
        }, onError = onError, maxPixels = PORTRAIT_MAX_PIXELS, onOutOfMemory = { image ->
            saveUnprocessed(image, "PORTRAIT", location, shutterAt, onSuccess, onError, currentPrefs.mirrorSelfies && isFrontCamera)
        })
    }

    /**
     * The photo of a shot that ran out of memory: the camera's own JPEG from [image] (the caller
     * closes it), full size and as the sensor delivered it, without the app's processing.
     */
    private suspend fun saveUnprocessed(
        image: ImageProxy,
        prefix: String,
        location: Location?,
        takenAt: Long,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
        mirrored: Boolean = false,
    ) {
        val uri = if (!PhotoColor.isJpegFormat(image.format)) null else {
            Log.w(TAG, "Saving the camera's JPEG as it is (${image.width}x${image.height})")
            val jpeg = image.planes[0].buffer.duplicate().apply { rewind() }
            mediaSaver.saveCameraJpeg(jpeg, prefix, location, image.imageInfo.rotationDegrees, mirrored, takenAt)
        }
        withContext(Dispatchers.Main) {
            if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
        }
    }

    /** [bitmap] as JPEG bytes in memory. */
    private fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray =
        java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    /**
     * The depth photo's extra images from the depth Portrait blurred with ([depth]) and the
     * unblurred photo, or null (logged) when there is no usable depth: the photo is then saved
     * as a plain JPEG.
     */
    private fun depthAttachment(depth: PortraitSegmenter.DepthBuffer, originalJpeg: ByteArray?): MediaSaver.DepthAttachment? {
        if (!depth.filled) {
            Log.w(TAG, "Portrait depth: no depth from the network; saving without depth")
            return null
        }
        val levels = DynamicDepth.quantize(depth.values)
        if (levels == null) {
            Log.w(TAG, "Portrait depth: depth map is flat; saving without depth")
            return null
        }
        val pixels = IntArray(levels.size) { i ->
            val v = levels[i].toInt() and 0xFF
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val gray = Bitmap.createBitmap(pixels, depth.width, depth.height, Bitmap.Config.ARGB_8888)
        val depthJpeg = try {
            jpegBytes(gray, DEPTH_MAP_QUALITY)
        } finally {
            gray.recycle()
        }
        Log.i(TAG, "Portrait depth: ${depth.width}x${depth.height} map, ${depthJpeg.size} B, original ${originalJpeg?.size ?: 0} B")
        return MediaSaver.DepthAttachment(depthJpeg, originalJpeg)
    }

    /**
     * A viewfinder point (normalized, as [focusAt] gets it) in the upright photo that
     * [captureUprightBitmap] makes, which is cropped to the viewfinder: the viewfinder shows the
     * front camera mirrored and stays in portrait, the photo is mirrored only for "Keep selfies
     * as seen" and turned upright in the world (the analysis frames' [analysisDeviceRotation]).
     */
    private fun viewfinderToPhoto(p: PointF): PointF {
        val x = if (isFrontCamera) 1f - p.x else p.x
        val r = com.fearmikey.camera.data.engine.analysis.rotateNormalized(
            android.graphics.RectF(x, p.y, x, p.y), analysisDeviceRotation()
        )
        val mirror = currentPrefs.mirrorSelfies && isFrontCamera
        return PointF(if (mirror) 1f - r.left else r.left, r.top)
    }

    private fun captureBinnedPhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val capture = imageCapture ?: run {
            setShutterDone()
            onError(IllegalStateException("Camera not ready"))
            return
        }
        val location = locationProvider()
        // Zoom Enhance decides on the zoom, lenses and light at the shutter (see enhanceAndSave).
        val prefs = currentPrefs
        val zoom = zoomRatio
        val extra = extraCrop()
        val lensStops = if (prefs.zoomEnhanceActive && !isFrontCamera) currentLensStops() else null
        val iso = previewIso
        val shutterAt = System.currentTimeMillis()

        capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                setShutterDone()
                scope.launch(Dispatchers.Default) {
                    try {
                        // The frame goes back to CameraX as soon as it is binned: an enhanced
                        // photo is finished long after the next shots.
                        val binned = try {
                            processor.processPixelBinning(image, prefs.limits.maxDecodePixels)?.let { cropToViewfinder(it, extra) }
                                .also { if (it == null) saveUnprocessed(image, "IMG", location, shutterAt, onSuccess, onError) }
                        } catch (e: OutOfMemoryError) {
                            Log.e(TAG, "No memory for the 12 MP photo", e)
                            saveUnprocessed(image, "IMG", location, shutterAt, onSuccess, onError)
                            null
                        } finally {
                            image.close()
                        } ?: return@launch
                        val plan = lensStops?.let {
                            ZoomEnhance.plan(
                                binned.width, binned.height, zoom, it,
                                prefs.zoomEnhanceDetail, prefs.zoomEnhanceDenoise, iso, deviceSpecs,
                            )
                        }
                        if (plan != null) {
                            enhanceAndSave(binned, plan, zoom, location, shutterAt, onSuccess, onError)
                            return@launch
                        }
                        if (lensStops != null) {
                            Log.i(TAG, "Zoom Enhance not used at ${zoom}x: ${ZoomEnhance.digitalZoom(zoom, lensStops.stops)}x past a lens, one ${binned.width}x${binned.height} photo")
                        }
                        val uri = mediaSaver.saveJpeg(binned, "IMG", location)
                        binned.recycle()
                        withContext(Dispatchers.Main) {
                            if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Binned capture failed", e)
                        withContext(Dispatchers.Main) { onError(e) }
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.e(TAG, "takePicture error: ${exception.message}", exception)
                setShutterDone()
                onError(exception)
            }
        })
    }

    /**
     * Zoom Enhance: saves [photo] as usual, then hands the shutter back (like Portrait) and
     * saves an upscaled copy (IMG_ENHANCED_, dated 1 ms later so it is the newest item and
     * the thumbnail), one photo at a time behind the next shots. If the enhancement fails the
     * original is the result. Recycles [photo]. [makeSource], called once the original is
     * saved, gives what the network upscales instead of [photo] (a merged burst at its grid
     * size), always to [photo]'s size.
     */
    private suspend fun enhanceAndSave(
        photo: Bitmap,
        plan: ZoomEnhancePlan,
        zoom: Float,
        location: Location?,
        shutterAt: Long,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
        onOriginalSaved: () -> Unit = {},
        makeSource: (() -> EnhanceSource?)? = null,
    ) {
        val handOff = pendingEnhancements.incrementAndGet() <= ENHANCE_MAX_PENDING
        // Hold the process until the copy is saved, so leaving the app right away doesn't lose it.
        val appContext = context.applicationContext
        com.fearmikey.camera.BackgroundSaveService.acquire(appContext)
        try {
            if (handOff) withContext(Dispatchers.Main) { captureHandedOffListener?.invoke() }
            val original = mediaSaver.saveJpeg(photo, "IMG", location, takenAt = shutterAt)
            onOriginalSaved()
            var source: EnhanceSource? = null
            val enhanced = try {
                source = makeSource?.invoke()
                val used = source?.plan ?: plan
                enhanceQueue.withLock {
                    val result = processor.enhanceZoom(source?.bitmap ?: photo, used, photo.width, photo.height)
                    if (result == null) {
                        Log.w(TAG, "Zoom Enhance failed; keeping the original only")
                        null
                    } else {
                        // Same framing as the photo: it keeps the photo's color space and gain map.
                        ImageTags.carry(photo, result.bitmap)
                        Log.i(
                            TAG,
                            "Zoom Enhance: ${zoom}x (${used.digitalZoom}x digital), ${photo.width}x${photo.height} " +
                                "via ${used.inputWidth}x${used.inputHeight}, denoise ${used.denoise}, ${result.elapsedMs} ms"
                        )
                        mediaSaver.saveJpeg(
                            result.bitmap, "IMG_ENHANCED", location,
                            userComment = ZoomEnhancer.captureNote(used, zoom, result.elapsedMs) + (source?.note ?: ""),
                            takenAt = shutterAt + 1,
                        ).also { result.bitmap.recycle() }
                    }
                }
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "No memory for the enhanced copy; keeping the original only", e)
                null
            }
            source?.bitmap?.recycle()
            photo.recycle()
            val uri = enhanced ?: original
            withContext(Dispatchers.Main) {
                if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
            }
        } finally {
            pendingEnhancements.decrementAndGet()
            com.fearmikey.camera.BackgroundSaveService.release(appContext)
        }
    }

    /** What a Zoom Enhance burst keeps from the shutter press (see [zoomBurstShot]). */
    class ZoomShot(
        val prefs: UserPreferences,
        val zoom: Float,
        val lensStops: LensStops,
        val digitalZoom: Float,
        val iso: Int?,
        val location: Location?,
        val shutterAt: Long,
    )

    /**
     * The shot to take as a Zoom Enhance burst (domain/model/ZoomBurst.kt) now, or null when this
     * Photo shot is a single one. HybridCaptureEngine also checks the pipeline (PHOTO) and passes
     * [manualControls] (the adjustments panel is open: the burst would ignore its settings). Main thread.
     */
    fun zoomBurstShot(manualControls: Boolean): ZoomShot? {
        val prefs = currentPrefs
        if (currentMode != CameraMode.PHOTO || !prefs.zoomEnhanceActive || isFrontCamera) return null
        val stops = currentLensStops()
        val digital = ZoomEnhance.digitalZoom(zoomRatio, stops.stops)
        if (!ZoomBurst.applies(prefs, isFrontCamera, com.fearmikey.camera.domain.model.CapturePipeline.PHOTO, zoomRatio, stops, manualControls)) return null
        return ZoomShot(prefs, zoomRatio, stops, digital, previewIso, locationProvider(), System.currentTimeMillis())
    }

    /** HybridCaptureEngine decides (it knows the pipeline); see [zoomBurstShot]. */
    override fun plansZoomBurst(): Boolean = false

    /**
     * Finishes a Zoom Enhance burst that Camera2 shot (the camera is CameraX's again): its
     * full-size photo ([photoJpeg]) is saved as the original, and the merged frames
     * (or, when they don't fit together, that photo) are what Zoom Enhance upscales for the copy.
     * Same hand-off, queue and files as a single-photo Zoom Enhance ([enhanceAndSave]).
     * Owns [merger].
     */
    fun finishZoomBurst(
        merger: ZoomBurstMerger,
        photoJpeg: ByteArray,
        shot: ZoomShot,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
    ) {
        scope.launch(Dispatchers.Default) {
            var saved = false
            try {
                ZoomBurst.photoOrJpeg(
                    decode = { merger.uprightPhoto(photoJpeg) },
                    saved = { saved },
                    saveJpeg = { saveBurstJpeg(merger, photoJpeg, shot, onSuccess, onError) },
                ) { photo ->
                    val plan = ZoomEnhance.plan(
                        photo.width, photo.height, shot.zoom, shot.lensStops,
                        shot.prefs.zoomEnhanceDetail, shot.prefs.zoomEnhanceDenoise, shot.iso, deviceSpecs,
                    )
                    if (plan == null) {
                        val uri = mediaSaver.saveJpeg(photo, "IMG", shot.location, takenAt = shot.shutterAt)
                        saved = true
                        photo.recycle()
                        withContext(Dispatchers.Main) {
                            if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
                        }
                        return@launch
                    }
                    enhanceAndSave(
                        photo, plan, shot.zoom, shot.location, shot.shutterAt, onSuccess, onError,
                        onOriginalSaved = { saved = true },
                    ) { mergedSource(merger, plan, photo, shot) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Zoom burst failed", e)
                withContext(Dispatchers.Main) { onError(e) }
            } catch (e: OutOfMemoryError) { // after the photo was saved
                Log.e(TAG, "Zoom burst: out of memory after saving the photo", e)
                withContext(Dispatchers.Main) { onError(Exception("Not enough memory", e)) }
            } finally {
                merger.release()
            }
        }
    }

    /** No memory to decode the burst's photo: the camera's own JPEG is the photo, without an enhanced copy. */
    private suspend fun saveBurstJpeg(
        merger: ZoomBurstMerger, jpeg: ByteArray, shot: ZoomShot, onSuccess: (String) -> Unit, onError: (Exception) -> Unit,
    ) {
        Log.w(TAG, "Zoom burst: photo not decoded; saving the camera's JPEG as it is")
        val uri = mediaSaver.saveCameraJpeg(
            java.nio.ByteBuffer.wrap(jpeg), "IMG", shot.location, merger.rotationDegrees, takenAt = shot.shutterAt,
        )
        withContext(Dispatchers.Main) {
            if (uri != null) onSuccess(uri.toString()) else onError(Exception("Failed to save photo"))
        }
    }

    /** The merged burst as Zoom Enhance's source, or null (use the photo) when too little of it fits together. */
    private fun mergedSource(merger: ZoomBurstMerger, plan: ZoomEnhancePlan, photo: Bitmap, shot: ZoomShot): EnhanceSource? {
        val merged = merger.finish(photo)
        val use = merged != null && ZoomBurst.mergeIsUsable(merged.merged, merged.matchedPercent, merged.blownPercent)
        Log.i(
            TAG, "Zoom burst: ${merged?.merged ?: 0} of ${merged?.received ?: 0} frames merged, " +
                "${merged?.matchedPercent ?: 0}% matched, ${merged?.blownPercent ?: 0}% blown out -> enhancing the ${if (use) "merge" else "single photo"}"
        )
        if (merged == null || !use) {
            merged?.grid?.recycle()
            return null
        }
        val burstPlan = ZoomBurst.enhancePlan(
            plan, photo.width, photo.height, merged.grid.width, ZoomBurst.DETAIL_GAIN,
            merged.merged, shot.iso, shot.prefs.zoomEnhanceDenoise,
        )
        return EnhanceSource(merged.grid, burstPlan, ", burst ${merged.merged} of ${merged.received} frames")
    }

    /** What Zoom Enhance upscales instead of the photo itself. */
    private class EnhanceSource(val bitmap: Bitmap, val plan: ZoomEnhancePlan, val note: String)

    /** The current camera's lens stops for Zoom Enhance (ZoomPresets.enhanceStops); 1x until known. */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun currentLensStops(): LensStops {
        val info = camera?.cameraInfo ?: return LensStops(listOf(1f))
        val id = androidx.camera.camera2.interop.Camera2CameraInfo.from(info).cameraId
        return enhanceStopCache[id] ?: LensStops(zoomPresetCache[id]?.first ?: listOf(1f))
    }

    private fun FlashMode.toCameraX(): Int = when (this) {
        FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        FlashMode.ON -> ImageCapture.FLASH_MODE_ON
        FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
    }

    private companion object {
        /** The stabilization for a new zoom is picked once the zoom has rested this long. */
        private const val ZOOM_REST_MS = 300L
        const val TAG = "CameraXProvider"
        // Tap-to-focus region as a fraction of the frame: small enough to pick a subject
        // (not the background behind it), big enough to hold some texture.
        const val TAP_METERING_SIZE = 0.1f
        /** Long-press lock: converged preview frames in a row before exposure is frozen. */
        const val AE_SETTLED_FRAMES = 4
        /** Long-press lock: exposure is frozen after this long even if AE never reports converged. */
        const val AE_SETTLE_TIMEOUT_MS = 1500L
        /** [logPortraitLens]: at most one line per this long. */
        const val LENS_LOG_MIN_MS = 100L
        /** [withSetShutter] shoots after two shutter times plus this, even if the switch is unconfirmed. */
        const val SET_SHUTTER_APPLY_MARGIN_MS = 500L
        // Panorama analysis stream (4:3). The stitched height is the long side.
        const val PANO_ANALYSIS_W = 1600
        const val PANO_ANALYSIS_H = 1200
        const val DEFAULT_TAN_HALF_FOV = 0.7f // ~70 degrees across the long side
        /** How long the recording stays muted after the start chime (chime length plus margin). */
        const val START_CHIME_MS = 800L
        const val LOW_LIGHT_ENTER = 40.0 // e.g. ISO 1600 at 1/40 s
        const val LOW_LIGHT_EXIT = 20.0
        // Portrait works on <= ~12.6MP: full-sensor (e.g. 50MP) bitmaps would cost ~200MB each
        // and the segmentation/blur run at fixed working sizes anyway.
        const val PORTRAIT_MAX_PIXELS = 12_600_000L
        /** Scan stills: plenty for text at A4 (about 300 dpi), light enough to flatten quickly. */
        const val SCAN_MAX_PIXELS = 12_600_000L
        /** Full-resolution shots past the camera's maximum zoom: the crop scaled to at most this. */
        const val EXTENDED_ZOOM_MAX_PIXELS = 12_600_000.0
        // Portraits that may be waiting or in work behind the shutter (see capturePortrait).
        const val PORTRAIT_MAX_PENDING = 2

        /** JPEG quality of a depth photo's unblurred original and of its depth map (AOSP: the main JPEG's). */
        const val DEPTH_ORIGINAL_QUALITY = 95
        const val DEPTH_MAP_QUALITY = 95
        // Zoom Enhance copies that may be waiting or in work behind the shutter (see enhanceAndSave).
        const val ENHANCE_MAX_PENDING = 2
        // Crop ratios are passed to CameraX as integer Rationals: long side x 1000 / 1000.
        const val CROP_RATIO_SCALE = 1000
    }
}
