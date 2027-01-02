package com.fearmikey.camera.data.engine

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.BuildConfig
import com.fearmikey.camera.data.engine.gesture.GestureResult
import com.fearmikey.camera.data.engine.processing.ImageProcessor
import com.fearmikey.camera.data.engine.processing.ImageTags
import com.fearmikey.camera.data.engine.processing.NightStacker
import com.fearmikey.camera.data.engine.processing.isFullRange
import com.fearmikey.camera.data.engine.processing.ZoomBurstMerger
import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CaptureProblem
import com.fearmikey.camera.domain.model.CaptureProblemException
import com.fearmikey.camera.domain.model.CaptureStage
import com.fearmikey.camera.data.repository.MediaSaver
import com.fearmikey.camera.data.repository.NightTestData
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CapturePipeline
import com.fearmikey.camera.domain.model.ExposureExif
import com.fearmikey.camera.domain.model.ExtendedZoom
import com.fearmikey.camera.domain.model.FeatureLevel
import com.fearmikey.camera.domain.model.FlashMode
import com.fearmikey.camera.domain.model.FrameGeometry
import com.fearmikey.camera.domain.model.HdrBracket
import com.fearmikey.camera.domain.model.HighSpeedConfig
import com.fearmikey.camera.domain.model.SlowMotion
import com.fearmikey.camera.domain.model.ImageSaveMode
import com.fearmikey.camera.domain.model.LensVideo
import com.fearmikey.camera.domain.model.LensVideoStream
import com.fearmikey.camera.domain.model.MediaKind
import com.fearmikey.camera.domain.model.MicUse
import com.fearmikey.camera.domain.model.ModeCapabilities
import com.fearmikey.camera.domain.model.NightBurstGate
import com.fearmikey.camera.domain.model.NightExposure
import com.fearmikey.camera.domain.model.NightFocus
import com.fearmikey.camera.domain.model.NightHoldEstimate
import com.fearmikey.camera.domain.model.NightHoldHistory
import com.fearmikey.camera.domain.model.NightHoldLimit
import com.fearmikey.camera.domain.model.NightLens
import com.fearmikey.camera.domain.model.NightPreviewPacer
import com.fearmikey.camera.domain.model.NightQuickBurst
import com.fearmikey.camera.domain.model.NightStart
import com.fearmikey.camera.domain.model.NightTestSeries
import com.fearmikey.camera.domain.model.PhotoColor
import com.fearmikey.camera.domain.model.PhotoType
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.RawFallback
import com.fearmikey.camera.domain.model.RawPhotoFailed
import com.fearmikey.camera.domain.model.SceneLight
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.VideoCodec
import com.fearmikey.camera.domain.model.VideoEncodingPolicy
import com.fearmikey.camera.domain.model.VideoStabilizationPolicy
import com.fearmikey.camera.domain.model.YuvRange
import com.fearmikey.camera.domain.model.ZoomBurst
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Direct Camera2 access for features CameraX cannot express:
 *  - Night: manual-exposure YUV burst merged by [NightStacker]
 *  - HDR: deterministic exposure bracket fused with OpenCV Mertens
 *  - RAW+JPEG stills (DNG via [DngCreator])
 *  - Slow motion via a constrained high-speed session + [MediaRecorder]
 *  - Astro: long manual-exposure interval shooting for star trails ([AstroCapture])
 *
 * The caller ([HybridCaptureEngine]) must release CameraX before calling into
 * this class and restore it afterwards. Callbacks may arrive on a background thread.
 */
class Camera2Provider(
    private val context: Context,
    private val processor: ImageProcessor,
    private val mediaSaver: MediaSaver,
    private val externalMics: ExternalMics,
    private val locationProvider: () -> Location?,
) : CaptureEngine {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    /** Never: the viewfinder in Video is CameraX's. */
    override val wideVideoViewfinder: kotlinx.coroutines.flow.StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var currentMode: CameraMode = CameraMode.PHOTO
    private var currentProConfig: ProConfig = ProConfig()
    /** Manual controls panel is on; [currentProConfig] only applies while it is. */
    @Volatile private var isProMode = false
    private var currentPrefs: UserPreferences = UserPreferences()
    private var currentCameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    @Volatile private var currentZoomRatio: Float = 1.0f
    private var targetRotation: Int = Surface.ROTATION_0
    private var exposureIndex: Int = 0
    /** Visible viewfinder width / height (setViewfinderAspectRatio); null until measured. */
    @Volatile private var viewfinderWOverH: Float? = null
    /** Last tap (normalized viewfinder position) until cancelFocus or a camera switch. */
    @Volatile private var focusPoint: Pair<Float, Float>? = null
    /** Lens position (diopters) of a long-press lock (setLockedFocusDistance); null without one. */
    @Volatile private var lockedFocusDistance: Float? = null
    /** Where the viewfinder was in focus a moment ago (setViewfinderFocus), or null. */
    @Volatile private var viewfinderFocus: NightFocus.Reading? = null

    @Volatile private var progressListener: ((Float) -> Unit)? = null
    @Volatile private var nightPreviewListener: ((android.graphics.Bitmap) -> Unit)? = null
    @Volatile private var nightPreviewShown: () -> Boolean = { true }

    private fun reportProgress(progress: Float) {
        progressListener?.invoke(progress.coerceIn(0f, 1f))
    }

    @Volatile private var stageListener: ((CaptureStage) -> Unit)? = null

    /**
     * Ends the running stack's burst early (set by captureStack while it runs; must be run on
     * the background thread, see [finishCaptureEarly]).
     */
    @Volatile private var stackStopper: (() -> Unit)? = null

    /** Tells the running stack that the camera is gone (set by captureStack while it runs). Background thread. */
    private var cameraLost: ((Exception) -> Unit)? = null

    // Recording state (Slow motion, Time lapse). Only touched on the background thread: start,
    // stop, pause and abort are all posted there, so a stop can't race a start that is still
    // opening the camera.
    private var mediaRecorder: MediaRecorder? = null
    private var slowMoUri: Uri? = null
    private var slowMoPfd: ParcelFileDescriptor? = null
    /** Surface over the UI's recording preview texture for the current recording. */
    private var recordingPreviewSurface: Surface? = null
    /** Bumped by every stop/abort; callbacks of an older start see a new value and back out. */
    private var recordingToken = 0
    @Volatile private var recordingPreview: RecordingPreviewTarget? = null
    /** Slow-motion configurations per camera id (static characteristics). */
    private val highSpeedConfigCache = java.util.concurrent.ConcurrentHashMap<String, List<HighSpeedConfig>>()
    /** getSlowMotionFrameRates per facing and chosen lens ("front", "back", or a LensSelectors id). */
    private val slowMotionRatesCache = java.util.concurrent.ConcurrentHashMap<String, List<Int>>()

    private fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("Camera2Background").also { it.start() }
            backgroundHandler = Handler(backgroundThread!!.looper)
        }
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread ?: return
        backgroundThread = null
        backgroundHandler = null
        thread.quitSafely()
    }

    private fun handlerExecutor(): Executor =
        backgroundHandler?.let { h -> Executor { r -> h.post(r) } } ?: ContextCompat.getMainExecutor(context)

    private fun createSession(
        camera: CameraDevice,
        surfaces: List<Surface>,
        type: Int = SessionConfiguration.SESSION_REGULAR,
        onConfigured: (CameraCaptureSession) -> Unit,
        onFailed: () -> Unit,
        /** Rich color: Display P3 for every stream (only when [displayP3For] said yes). */
        displayP3: Boolean = false,
    ) {
        val config = SessionConfiguration(
            type,
            surfaces.map { OutputConfiguration(it) },
            handlerExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    onConfigured(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = onFailed()
            }
        )
        if (displayP3 && Build.VERSION.SDK_INT >= PhotoColor.MIN_SDK) config.setColorSpace(ColorSpace.Named.DISPLAY_P3)
        camera.createCaptureSession(config)
    }

    /**
     * Rich color for this capture: Display P3 when the setting is on and the camera lists it for
     * every stream format of the session ([PhotoColor.useDisplayP3]). Logged once per capture.
     */
    private fun displayP3For(chars: CameraCharacteristics, pipeline: CapturePipeline, formats: List<Int>): Boolean {
        if (!currentPrefs.richColor) return false
        val p3 = PhotoColor.useDisplayP3(
            true, Build.VERSION.SDK_INT, pipeline, PhotoColorSupport.displayP3Formats(chars), formats,
        )
        Log.i(TAG, if (p3) "Rich color: Display P3 for $pipeline" else "Rich color unsupported for $pipeline -> sRGB")
        return p3
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(cameraId: String, onOpened: (CameraDevice) -> Unit, onError: (Exception) -> Unit) {
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    CaptureSilencer.mute(camera, vibrationOnly = currentMode == CameraMode.TIME_LAPSE)
                    onOpened(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice == camera) {
                        cameraDevice = null
                        cameraLost?.invoke(Exception("Camera taken by another app"))
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice == camera) cameraDevice = null
                    val e = CaptureProblemException(CaptureProblem.CAMERA_NOT_OPENED, error)
                    cameraLost?.invoke(e)
                    onError(e)
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onError(e)
        }
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
    }

    override fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector,
        meteringPointProvider: MeteringPointProvider
    ) {
        // Camera2 opens the device on demand; just remember which lens to use. A new lens
        // starts at 1x (like CameraX); the ViewModel then sends the mode's starting zoom.
        if (cameraSelector != currentCameraSelector) {
            currentZoomRatio = 1f
            focusPoint = null
            lockedFocusDistance = null
        }
        currentCameraSelector = cameraSelector
        // For the next Night capture's countdown, which is computed at the touch (expectHold).
        if (holdLens?.first != cameraSelector) {
            kotlin.concurrent.thread(name = "NightHoldLens") {
                runCatching {
                    newHold(0L, null)
                    tapMetering(lensFor(cameraSelector)!!.third)
                    lensFor(cameraSelector)?.let { (_, id, chars) -> chars.physicalCameraIds.forEach { lensZoom(id, it) } }
                }
            }
        }
    }

    private val isFrontCamera: Boolean
        get() = currentCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    override fun setMode(mode: CameraMode) {
        currentMode = mode
    }

    override fun applySettings(prefs: UserPreferences) {
        currentPrefs = prefs
    }

    override fun getCapabilities(): CameraHardwareCapabilities? {
        val cameraId = findCameraId(currentCameraSelector) ?: return null
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)

        val isoRange = characteristics[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val shutterSpeedRange =
            characteristics[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(1_000_000L, 1_000_000_000L)
        val minFocusDistance = characteristics[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0.0f
        val zoomRange = characteristics[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] ?: Range(1.0f, 10.0f)
        val isFront = characteristics[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT

        val labelScale = ZoomPresets.labelScale(cameraManager, cameraId, isFront)
        return CameraHardwareCapabilities(
            isoRange = isoRange,
            shutterSpeedRange = shutterSpeedRange,
            minFocusDistance = minFocusDistance,
            zoomRange = zoomRange,
            zoomPresets = ZoomPresets.compute(cameraManager, cameraId, zoomRange.lower, zoomRange.upper, isFront, labelScale),
            zoomLabelScale = labelScale,
            fps60Resolutions = FrameRateSupport.of(cameraId, characteristics),
            videoResolutions = VideoResolutionSupport.of(cameraId, characteristics),
            hasFlashUnit = characteristics[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
        )
    }

    /**
     * Standalone entry point (HybridCaptureEngine calls [capture] with the pipeline it routed,
     * including Auto Night). Routes with [ModeCapabilities.pipelineFor] like the router does.
     */
    override fun capturePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit) {
        val pipeline = ModeCapabilities.pipelineFor(
            currentMode, isFrontCamera, currentPrefs,
            manualExposure = isProMode && currentProConfig.hasManualExposure,
        )
        capture(if (pipeline.usesCamera2) pipeline else CapturePipeline.RAW_STILL, onSuccess, onError, onTaken)
    }

    /**
     * Runs one Camera2 still [pipeline] (Night, Long exposure, HDR or RAW + JPEG still). [onTaken]
     * (camera thread): the exposure of the photo, or of HDR's first frame, began. Night and Long
     * exposure don't report it.
     */
    fun capture(pipeline: CapturePipeline, onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit) {
        if (pipeline in setOf(CapturePipeline.VIDEO, CapturePipeline.SLOW_MO, CapturePipeline.TIME_LAPSE)) {
            onError(Exception("Use the record button in video modes."))
            return
        }
        if (pipeline == CapturePipeline.ASTRO) {
            onError(Exception("Astro sessions start with startAstro."))
            return
        }
        if (pipeline == CapturePipeline.ZOOM_BURST) {
            onError(Exception("Zoom Enhance bursts start with captureZoomBurst."))
            return
        }
        runCapture(onSuccess, onError) { camera, ok, err ->
            when (pipeline) {
                CapturePipeline.NIGHT -> captureStack(camera, StackKind.NIGHT, ok, err)
                CapturePipeline.LONG_EXPOSURE -> captureStack(camera, StackKind.LONG_EXPOSURE, ok, err)
                CapturePipeline.HDR -> captureHdr(camera, ok, err, onTaken)
                else -> captureStill(camera, ok, err, onTaken)
            }
        }
    }

    /** The test pictures of "Save Night test data" (debug builds) take time of their own. */
    private fun captureTimeoutMs(): Long =
        if (BuildConfig.DEBUG && currentPrefs.nightTestData) CAPTURE_TIMEOUT_MS + TEST_SERIES_TIMEOUT_MS else CAPTURE_TIMEOUT_MS

    /** Opens the current lens and runs [block] with single-shot completion callbacks and a timeout. */
    private fun runCapture(
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
        block: (CameraDevice, (String) -> Unit, (Exception) -> Unit) -> Unit,
    ) {
        startBackgroundThread()
        val cameraId = findCameraId(currentCameraSelector) ?: run {
            onError(Exception("No camera found"))
            return
        }
        // Guarantee exactly one completion callback and always release the device.
        val done = AtomicBoolean(false)
        val finishOk: (String) -> Unit = { uri ->
            if (done.compareAndSet(false, true)) {
                closeCamera()
                onSuccess(uri)
            }
        }
        val finishErr: (Exception) -> Unit = { e ->
            if (done.compareAndSet(false, true)) {
                closeCamera()
                onError(e)
            }
        }
        // Never leave the UI stuck in "processing" if a frame goes missing.
        backgroundHandler?.postDelayed({
            finishErr(java.util.concurrent.TimeoutException("Capture timed out"))
        }, captureTimeoutMs())
        // Off the main thread: opening waits for the camera service, and for CameraX to have let go.
        val open = { openCamera(cameraId, { block(it, finishOk, finishErr) }, finishErr) }
        backgroundHandler?.post(open) ?: open()
    }

    // ---------------------------------------------------------------------
    // Night's countdown (NightHold.kt)
    // ---------------------------------------------------------------------

    /** The running (or just touched) Night capture's estimate, and where its timing is kept. */
    private class Hold(
        val estimate: NightHoldEstimate,
        /** The viewfinder at the touch. */
        val viewfinder: ViewfinderReading?,
        val camera: String,
        val light: SceneLight,
        val start: NightStart,
        /** Set when the camera would change to a longer lens than the viewfinder's (NightLens): the zoom to shoot with. */
        val sameLensZoom: Float?,
    )

    /**
     * Another lens than the viewfinder's took a Night photo all the same (camera and zoom): from then on
     * photos there measure for themselves.
     */
    private val lensChanges: MutableSet<Pair<String, Float>> = ConcurrentHashMap.newKeySet()

    /** [Hold.sameLensZoom] of the capture that is running. */
    @Volatile private var shotZoom: Float? = null

    /** The zoom the camera is asked for. */
    private fun cameraZoom(): Float = shotZoom ?: ExtendedZoom.hardwareRatio(currentZoomRatio, maxHardwareZoom())

    @Volatile private var touchedHold: Hold? = null
    private val holdPrefs = context.applicationContext.getSharedPreferences("night_hold_2", Context.MODE_PRIVATE)

    /** Read and written under its own lock: the touch reads on the main thread. */
    private val holdHistory by lazy {
        NightHoldHistory(holdPrefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap())
    }

    override fun expectHold(touchNs: Long): CaptureStage? = expectHold(touchNs, null)

    /**
     * [CaptureEngine.expectHold] with what the [viewfinder] reported last: it says how long the burst
     * will be, and the capture starts from it.
     */
    fun expectHold(touchNs: Long, viewfinder: ViewfinderReading?): CaptureStage? {
        touchedHold = null
        val hold = runCatching { newHold(touchNs, viewfinder) }
            .onFailure { Log.w(TAG, "Night: no estimate at the touch", it) }.getOrNull() ?: return null
        touchedHold = hold
        return hold.estimate.started()
    }

    /** The lens in use and its fixed properties, looked up ahead: asking the camera service takes milliseconds. */
    @Volatile private var holdLens: Triple<CameraSelector, String, CameraCharacteristics>? = null

    private fun lensFor(selector: CameraSelector): Triple<CameraSelector, String, CameraCharacteristics>? {
        holdLens?.takeIf { it.first == selector }?.let { return it }
        val id = findCameraId(selector) ?: return null
        return Triple(selector, id, cameraManager.getCameraCharacteristics(id)).also { holdLens = it }
    }

    /** The phone's memory in bytes (0 if unknown). */
    private val totalRam: Long by lazy {
        runCatching {
            android.app.ActivityManager.MemoryInfo().also { context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        }.getOrDefault(0L)
    }

    private fun newHold(touchNs: Long, viewfinder: ViewfinderReading?): Hold? {
        val (_, id, chars) = lensFor(currentCameraSelector) ?: return null
        val light = SceneLight.of(viewfinder?.metered)
        val metered = viewfinder?.metered ?: viewfinder?.latest
        val sameLensZoom = NightLens.sameLensZoom(currentZoomRatio, viewfinder?.focus?.lens?.let { lensZoom(id, it) }, telephotos(id))
        // Exposure, focus and colors only mean something for the lens they were read from.
        val start = NightStart.of(
            (id to currentZoomRatio) !in lensChanges && fromViewfinder(chars, viewfinder) != null, viewfinder?.converged == true, light,
        )
        val expected = synchronized(holdHistory) { holdHistory.expected(id, start, light) }
        val limitMs = NightHoldLimit.ms(metered, viewfinder?.fNumber)
        val quick = viewfinder?.metered?.let {
            NightQuickBurst.of(
                it, nightLimits(chars, pickSize(chars, ImageFormat.YUV_420_888, MAX_NIGHT_PIXELS), id, viewfinder.focus.lens),
                NightHoldLimit.burstLeftNs(limitMs, expected.leadInMs),
            )
        } ?: NightQuickBurst.UNKNOWN
        return Hold(NightHoldEstimate(expected, quick, touchNs, limitMs), viewfinder, id, light, start, sameLensZoom)
    }

    /**
     * The viewfinder's exposure and focus for a Night capture that starts without metering of its
     * own; null when something is missing or can't be set by hand. The colors come with it
     * ([ViewfinderReading.color]).
     */
    private fun fromViewfinder(chars: CameraCharacteristics, viewfinder: ViewfinderReading?): Meter? {
        val metered = viewfinder?.metered ?: return null
        if (!supportsManualSensor(chars) || !canSetColor(chars, viewfinder)) return null
        val zoom = ExtendedZoom.hardwareRatio(currentZoomRatio, maxHardwareZoom())
        val nearest = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        // Another lens may take over in the new session: a position only means the same there if it is a distance.
        val distances = chars.physicalCameraIds.size < 2 || (chars[CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION] ?: 0) !=
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
        val distance = when {
            nearest <= 0f -> null // fixed focus
            else -> lockedFocus(chars)
                ?: NightFocus.fromViewfinder(viewfinder.focus, viewfinderFocus, focusPoint != null, zoom).takeIf { distances }
                ?: return null
        }
        return Meter(metered.exposureNs, metered.iso, metered.boost, distance, viewfinder.focus)
    }

    /** Whether a Night session can take the viewfinder's colors. Its color matrix is for sRGB, not for Rich color. */
    private fun canSetColor(chars: CameraCharacteristics, viewfinder: ViewfinderReading?): Boolean =
        viewfinder?.color != null && ViewfinderReading.takesWhiteBalance(chars) && !currentPrefs.richColor

    /**
     * Remembers how long [hold]'s steps took, for the next countdown. [endNs]: the last frame was exposed.
     * [complete]: not stopped by hand, no frame lost.
     */
    private fun holdFinished(hold: Hold, complete: Boolean, endNs: Long, firstFrameMs: Long, frames: String) {
        val took = hold.estimate.finished(endNs)
        val totalMs = (endNs - hold.estimate.startNs) / 1_000_000
        Log.i(
            TAG, "Night hold: limit ${hold.estimate.limitMs} ms, expected ${hold.estimate.expectedMs} ms, took $totalMs ms " +
                "(first frame from $firstFrameMs ms, $frames, camera ${hold.camera}, ${hold.light} ${hold.start}, complete $complete, $took)"
        )
        if (totalMs > hold.estimate.limitMs + NightBurstGate.TOLERANCE_NS / 1_000_000) {
            Log.w(TAG, "Night hold: ${totalMs - hold.estimate.limitMs} ms over the limit")
        }
        if (!complete || took == null) return
        val stored = synchronized(holdHistory) { holdHistory.add(hold.camera, hold.start, hold.light, took) } ?: return
        holdPrefs.edit().putString(stored.first, stored.second).apply()
    }

    // ---------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------

    /**
     * Converged auto-exposure. [boost] is CONTROL_POST_RAW_SENSITIVITY_BOOST (100 = none): in
     * dark scenes AE adds digital gain after RAW on many devices (e.g. Pixels). It must be
     * carried over into manual requests, otherwise the shot is darker than the preview.
     */
    private class Meter(
        val exposureNs: Long?, val iso: Int?, val boost: Int?, val focusDistance: Float?,
        /** Autofocus' verdict and the lens in use when metering ended; null without any result. */
        val focus: NightFocus.Reading? = null,
        val result: CaptureResult? = null,
        /** How a Night burst keeps the lens in place. */
        val hold: NightFocus.Hold = NightFocus.Hold.DISTANCE,
    ) {
        fun focusedAt(distance: Float?, hold: NightFocus.Hold) = Meter(exposureNs, iso, boost, distance, focus, result, hold)
    }

    private fun characteristics(camera: CameraDevice) = cameraManager.getCameraCharacteristics(camera.id)

    private fun supportsManualSensor(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true

    private fun supportsRaw(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true

    /** What the viewfinder shows (long/short); photos are cropped to it. Null = no crop. */
    private fun photoAspect(): Float? = FrameGeometry.photoAspect(currentPrefs.aspectRatio, viewfinderWOverH)

    /**
     * Output size for [format] of at most [maxPixels] matching the viewfinder ([aspect]; 4:3 for
     * the square one), see [FrameGeometry.pickSize]. [preferExact]: a size of exactly that shape
     * if there is one (the camera's JPEG is then saved without re-encoding, unless it is square).
     */
    private fun pickSize(
        chars: CameraCharacteristics,
        format: Int,
        maxPixels: Long,
        aspect: Float? = FrameGeometry.captureAspect(currentPrefs.aspectRatio, viewfinderWOverH),
        preferExact: Boolean = false,
    ): Size {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(format)
            ?.map { it.width to it.height }
        val picked = sizes?.let { FrameGeometry.pickSize(it, maxPixels, aspect, preferExact) }
            ?: return Size(1920, 1080)
        return Size(picked.first, picked.second)
    }

    /**
     * Makes an upright [bitmap] match the viewfinder: center crop to [photoAspect] and, for
     * front-camera selfies with "Keep selfies as seen", the preview's mirror image. Recycles
     * [bitmap] when a new one is made.
     */
    private fun finishBitmap(bitmap: Bitmap, chars: CameraCharacteristics, extraCrop: Float = extraCrop()): Bitmap {
        val view = photoAspect()?.let { FrameGeometry.centerCrop(bitmap.width, bitmap.height, it) }
            ?: FrameGeometry.Box(0, 0, bitmap.width, bitmap.height)
        // Zoom past the camera's maximum: crop further and scale back to the view's size.
        val box = ExtendedZoom.cropBox(view, extraCrop)
        val mirror = currentPrefs.mirrorSelfies && isFront(chars)
        if (!mirror && box.width == bitmap.width && box.height == bitmap.height) return bitmap
        val matrix = Matrix().apply {
            if (box.width != view.width) postScale(view.width.toFloat() / box.width, view.height.toFloat() / box.height)
            if (mirror) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height, matrix, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    /** The middle of [preview], [crop] times enlarged in the viewfinder. */
    private fun cropped(preview: Bitmap, crop: Float): Bitmap {
        val box = ExtendedZoom.cropBox(FrameGeometry.Box(0, 0, preview.width, preview.height), crop)
        if (box.width == preview.width && box.height == preview.height) return preview
        return Bitmap.createBitmap(preview, box.left, box.top, box.width, box.height).also { if (it !== preview) preview.recycle() }
    }

    private fun isFront(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT

    /** Tap-to-focus for a Camera2 capture: [region] in active-array coordinates. */
    private class TapMetering(val region: MeteringRectangle, val focus: Boolean)

    /**
     * The last tap ([focusPoint]) as a metering region, mapped from the viewfinder to the
     * sensor like CameraX's tap-to-focus. 3A regions are relative to the zoomed field of view
     * (CONTROL_ZOOM_RATIO), so zoom needs no correction. Null without a tap or region support.
     */
    private fun tapMetering(chars: CameraCharacteristics): TapMetering? {
        // A long-press lock replaces the tap: the picture has been recomposed since, so the
        // spot now shows something else. The lens position is reused and the frame metered whole.
        if (lockedFocus(chars) != null) return null
        val extra = extraCrop()
        // The tap is on the visible (cropped) view; map it into the camera's zoomed frame.
        val (x, y) = focusPoint?.let { (px, py) -> ExtendedZoom.visibleToFrame(px, extra) to ExtendedZoom.visibleToFrame(py, extra) }
            ?: return null
        val active = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: return null
        val maxAf = chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0
        val maxAe = chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0
        val focus = maxAf > 0 && chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
            ?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
        if (!focus && maxAe <= 0) return null
        val (ax, ay) = FrameGeometry.viewfinderToSensor(
            x, y, viewfinderWOverH,
            streamAspect = FrameGeometry.previewStreamAspect(currentPrefs.aspectRatio),
            activeAspect = FrameGeometry.longOverShort(active.width(), active.height()),
            sensorOrientation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
            isFront = isFront(chars),
        )
        val w = (active.width() * TAP_REGION_SIZE / extra).roundToInt().coerceAtLeast(1)
        val h = (active.height() * TAP_REGION_SIZE / extra).roundToInt().coerceAtLeast(1)
        val left = ((ax * active.width()).roundToInt() - w / 2).coerceIn(0, active.width() - w)
        val top = ((ay * active.height()).roundToInt() - h / 2).coerceIn(0, active.height() - h)
        return TapMetering(MeteringRectangle(left, top, w, h, MeteringRectangle.METERING_WEIGHT_MAX), focus)
    }

    /** AF (AUTO mode, no trigger: keeps a locked lens), AE and AWB regions where supported. */
    private fun applyTapMetering(builder: CaptureRequest.Builder, chars: CameraCharacteristics, tap: TapMetering) {
        val regions = arrayOf(tap.region)
        if (tap.focus) {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            builder[CaptureRequest.CONTROL_AF_REGIONS] = regions
        }
        if ((chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0) > 0) {
            builder[CaptureRequest.CONTROL_AE_REGIONS] = regions
        }
        if ((chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AWB] ?: 0) > 0) {
            builder[CaptureRequest.CONTROL_AWB_REGIONS] = regions
        }
    }

    /**
     * Lens position (diopters) to shoot with under the viewfinder's long-press lock; null
     * without a lock, or where the lens can't be set (the tapped spot is then focused as usual).
     */
    private fun lockedFocus(chars: CameraCharacteristics): Float? {
        val distance = lockedFocusDistance ?: return null
        val nearest = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        val settable = nearest > 0f && chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
            ?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true
        return if (settable) distance.coerceIn(0f, nearest) else null
    }

    private fun applyLockedFocus(builder: CaptureRequest.Builder, distance: Float) {
        builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
        builder[CaptureRequest.LENS_FOCUS_DISTANCE] = distance
    }

    /** Small offscreen target used to let AE/AF/AWB converge before a burst. */
    private fun createWarmupSurface(chars: CameraCharacteristics): Pair<SurfaceTexture, Surface> {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputSizes(SurfaceTexture::class.java)
        val size = sizes?.filter { it.width <= 1280 }?.maxByOrNull { it.width * it.height } ?: Size(640, 480)
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(size.width, size.height) }
        return texture to Surface(texture)
    }

    /** Clockwise rotation that makes the sensor output upright for the current device rotation. */
    private fun outputRotation(chars: CameraCharacteristics): Int {
        val sensor = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
        val device = when (targetRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val front = chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        return if (front) (sensor + device) % 360 else (sensor - device + 360) % 360
    }

    override fun underwaterInCamera(): Boolean {
        val id = cameraDevice?.id ?: findCameraId(currentCameraSelector) ?: return false
        return try {
            UnderwaterOptions.forCamera(id, cameraManager.getCameraCharacteristics(id)).inCamera
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Underwater mode on a Camera2 request: the underwater white balance in the camera's color
     * pipeline when it allows it (UnderwaterOptions); otherwise nothing here (the photo is
     * corrected after saving, HybridCaptureEngine). Pro mode's own white balance wins.
     */
    private fun applyUnderwater(builder: CaptureRequest.Builder) {
        if (!currentPrefs.underwater) return
        val camera = cameraDevice ?: return
        val wb = try {
            UnderwaterOptions.forCamera(camera.id, characteristics(camera)).whiteBalance
        } catch (e: Exception) {
            null
        } ?: return
        UnderwaterOptions.apply(builder, wb)
    }

    private fun applyCommon(builder: CaptureRequest.Builder) {
        // Past the camera's maximum the rest is a crop of the result (extraCrop, finishBitmap).
        builder[CaptureRequest.CONTROL_ZOOM_RATIO] = cameraZoom()
        // Honor the user's brightness slider (metering during warm-up includes it).
        builder[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = exposureIndex
        applyUnderwater(builder)
    }

    /**
     * Runs a repeating auto request on [warmup] until AE (and AF if active) settle
     * or [timeoutMs] passes, then reports the converged exposure parameters.
     * [longExposureMetering] lets AE use the slowest frame rate the camera offers, so in the
     * dark it meters with a long exposure instead of maxing out gain at 1/30 s.
     * After a tap ([focusPoint]) AE/AWB meter the tapped spot and AF runs one AUTO scan there
     * (trigger), waiting for the lens to lock; the burst then keeps that focus. Under a
     * long-press lock ([lockedFocus]) the lens is set to the locked position instead and
     * nothing is scanned. [viewfinder]: the settled exposure of the viewfinder just before. Auto-exposure
     * starts over in the new session and creeps up to its answer; once it meters the same as the
     * viewfinder did, waiting for it to say so gains nothing.
     */
    private fun warmUp(
        camera: CameraDevice,
        session: CameraCaptureSession,
        warmup: Surface,
        timeoutMs: Long = 1500,
        longExposureMetering: Boolean = false,
        stopWhenPinned: Boolean = false,
        viewfinder: NightExposure.Metered? = null,
        tapExtraMs: Long = TAP_FOCUS_EXTRA_MS,
        onReady: (Meter) -> Unit,
    ) {
        val start = System.currentTimeMillis()
        val fired = AtomicBoolean(false)
        val chars = characteristics(camera)
        val lockedFocus = lockedFocus(chars)
        val tap = tapMetering(chars)
        val tapFocus = tap?.focus == true
        // An AF scan takes longer than continuous AF settling, especially at low frame rates.
        val timeout = if (tapFocus) timeoutMs + tapExtraMs else timeoutMs
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(warmup)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            if (longExposureMetering) {
                chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                    ?.minWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { it.upper })
                    ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }
            applyCommon(this)
            applyPhotoStabilization(this, chars)
            tap?.let { applyTapMetering(this, chars, it) }
            lockedFocus?.let { applyLockedFocus(this, it) }
        }
        var frames = 0
        val settling = AeSettling()
        var failedFrames = 0
        var lastResult: CaptureResult? = null
        // Reports once: when AE/AF settle, or when the time is up however results arrive. Some
        // drivers (Qualcomm CamX, e.g. Redmi Note 13 Pro 5G on LineageOS) fail the result
        // metadata of these frames, so onCaptureCompleted may never come; the timer below still
        // ends the warm-up. All callbacks run on the background handler thread.
        fun fire(result: CaptureResult?, why: String) {
            if (!fired.compareAndSet(false, true)) return
            try {
                session.stopRepeating()
            } catch (_: Exception) {
            }
            Log.i(TAG, "Warm-up done ($why): $frames frames, $failedFrames failed, ${System.currentTimeMillis() - start} ms")
            onReady(
                Meter(
                    result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result?.get(CaptureResult.SENSOR_SENSITIVITY),
                    result?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
                    result?.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    result?.let(NightFocusReader::read),
                    result,
                )
            )
        }
        backgroundHandler?.postDelayed({ fire(lastResult, "timer") }, timeout + WARMUP_GRACE_MS)
        session.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                failedFrames++
                if (System.currentTimeMillis() - start > timeout) fire(lastResult, "timeout, failed results")
            }

            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                frames++
                lastResult = result
                val ae = result[CaptureResult.CONTROL_AE_STATE]
                val af = result[CaptureResult.CONTROL_AF_STATE]
                settling.update(result)
                // In the dark AE never reports converged: it sits at its longest exposure and
                // highest gain until the timeout. Values that have stopped moving are its answer.
                val pinned = stopWhenPinned && settling.pinned
                // White balance starts over as well, and is locked for the burst: it has to be done too.
                val awb = result[CaptureResult.CONTROL_AWB_STATE]
                val awbDone = awb == null || awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                    awb == CaptureResult.CONTROL_AWB_STATE_LOCKED
                val asViewfinder = awbDone && NightExposure.meterAgrees(settling.metered, viewfinder)
                val aeDone = pinned || asViewfinder || ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                val locked = af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                // With the lens set by hand (long-press lock) AF reports INACTIVE: nothing to wait for.
                val afDone = af == null || lockedFocus != null || locked || (!tapFocus && (
                    af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED))
                val timedOut = System.currentTimeMillis() - start > timeout
                if ((frames >= 5 && aeDone && afDone) || timedOut) {
                    fire(result, if (timedOut) "timeout" else "converged")
                }
            }
        }, backgroundHandler)
        if (tapFocus) {
            // One AF scan on the tapped region; the repeating request (AUTO, no trigger) then
            // holds the lens where it locked.
            try {
                builder[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                session.capture(builder.build(), null, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "AF trigger failed", e)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Night mode
    // ---------------------------------------------------------------------

    /**
     * Multi-frame stacks. Night: long hand-holdable frames, merged and brightened in linear
     * light with a highlight roll-off. Long exposure: back-to-back frames at base ISO, averaged
     * in linear light for motion blur, with light-trail recovery.
     */
    private enum class StackKind(
        val label: String, val media: MediaKind, val prefix: String, val fallbackFrames: Int, val type: PhotoType? = null,
    ) {
        NIGHT("Night", MediaKind.NIGHT, "NIGHT", NightExposure.FRAMES_MIN, PhotoType.NIGHT),
        LONG_EXPOSURE("Long exposure", MediaKind.LONG_EXPOSURE, "LONG", LONG_EXPOSURE_FRAMES_MIN),
    }

    /**
     * Manual exposure for every frame of a stack. [frameDurationNs] >= [exposureNs]; equal
     * means no gap between frames. [boost] is null when the camera has no post-RAW boost
     * control; [digitalGain] is the brightness the sensor settings could not reach, applied (in
     * linear light) when the stack is merged.
     */
    private data class StackPlan(
        val exposureNs: Long,
        val frameDurationNs: Long,
        val iso: Int,
        val boost: Int?,
        val digitalGain: Float,
        val frames: Int,
        /** Night: the most the merge may brighten (NightExposure.MAX_MERGED_SENSITIVITY). */
        val maxMergeGain: Float = Float.MAX_VALUE,
    ) {
        /** What the sensor and ISP deliver (ns x ISO, boost included), without the merge gain. */
        val sensorAmount: Double get() = exposureNs.toDouble() * iso * (boost ?: 100) / 100.0
    }

    /** Splits an ISO-equivalent [sensitivity] into sensor ISO, post-RAW boost and merge gain. */
    private data class SensorGain(val iso: Int, val boost: Int?, val digitalGain: Float)

    private fun splitSensitivity(chars: CameraCharacteristics, sensitivity: Double): SensorGain {
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val boostRange = chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]
        val iso = sensitivity.toInt().coerceIn(isoRange.lower, isoRange.upper)
        var remaining = sensitivity / iso
        val boost = boostRange?.let { r -> (remaining * 100).roundToInt().coerceIn(r.lower, r.upper) }
        if (boost != null) remaining /= boost / 100.0
        return SensorGain(iso, boost, remaining.coerceIn(1.0, MAX_PLAN_GAIN).toFloat())
    }

    /** Metered exposure "amount" in ns x ISO, with the ISP's post-RAW gain folded in. */
    private fun meteredAmount(meter: Meter): Double =
        meter.exposureNs!!.toDouble() * meter.iso!! * (meter.boost ?: 100).coerceAtLeast(100) / 100.0

    /**
     * Longest hand-holdable time per frame. Without OIS every frame is smeared by hand shake,
     * and alignment can't undo blur within a frame. Shorter when zoomed in.
     */
    private fun handheldMaxExposureNs(chars: CameraCharacteristics): Long {
        val base = if (hasOis(chars)) HANDHELD_MAX_EXPOSURE_NS else HANDHELD_MAX_EXPOSURE_NO_OIS_NS
        return (base / currentZoomRatio.coerceAtLeast(1f)).toLong().coerceAtLeast(HANDHELD_MIN_EXPOSURE_NS)
    }

    /**
     * Night frames: the metered brightness (including AE's post-RAW boost) times [brighten],
     * with as much of it as possible in exposure time. The rules are [NightExposure.plan]; this
     * only reads the camera's limits. [brighten] comes from a test frame (see captureStack):
     * in a dark room AE is pinned at its limit and what it metered is still a black frame.
     * [availableNs]: time left for the burst.
     */
    private fun planNight(chars: CameraCharacteristics, meter: Meter, size: Size, brighten: Double, availableNs: Long): NightExposure.Plan =
        NightExposure.plan(
            NightExposure.Metered(meter.exposureNs!!, meter.iso!!, meter.boost),
            nightLimits(chars, size, cameraDevice?.id, meter.focus?.lens), brighten, availableNs,
        )

    private fun stackPlan(plan: NightExposure.Plan) =
        StackPlan(plan.exposureNs, plan.exposureNs, plan.iso, plan.boost, plan.digitalGain, plan.frames, plan.maxMergeGain)

    /** [lens]: the physical lens in use behind [camera], if known: it decides how long a frame may be. */
    private fun nightLimits(chars: CameraCharacteristics, size: Size, camera: String?, lens: String?): NightExposure.Limits {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val boostRange = chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]
        return NightExposure.Limits(
            exposureRangeNs = expRange.lower..expRange.upper,
            isoRange = isoRange.lower..isoRange.upper,
            boostRange = boostRange?.let { it.lower..it.upper },
            handheldMaxNs = handheldMaxExposureNs(chars),
            zoom = currentZoomRatio.coerceAtLeast(1f),
            handheldMax1xNs = if (hasOis(chars)) HANDHELD_MAX_EXPOSURE_NS else HANDHELD_MAX_EXPOSURE_NO_OIS_NS,
            hasOis = hasOis(chars),
            minFrameNs = minFrameDurationNs(chars, size),
            lensZoom = if (camera == null || lens == null) null else lensZoom(camera, lens),
        )
    }

    /** [meter] of a Night session of its own: with the focus it found, or the viewfinder's when it found none (NightFocus). */
    private fun nightFocus(meter: Meter, chars: CameraCharacteristics): Meter {
        // Shooting at another zoom to keep the lens (shotZoom) doesn't change where it focuses.
        val seen = viewfinderFocus?.let { f -> if (shotZoom != null && f.zoom == currentZoomRatio) f.copy(zoom = meter.focus?.zoom ?: f.zoom) else f }
        val choice = NightFocus.choose(
            meter.focus ?: return meter, seen,
            resting = physicalChars(chars, meter.focus.lens)[CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE]?.takeIf { it > 0f },
        )
        // Without a tap metering ran continuous autofocus, which a still request then locks.
        val lockable = chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
        val hold = if (lockable) NightFocus.hold(meter.focus, choice, tapMetering(chars)?.focus == true, lockedFocus(chars) != null) else NightFocus.Hold.DISTANCE
        Log.i(TAG, "Night: autofocus ${meter.focus.state} at ${meter.focusDistance}, burst at ${choice.distance} (viewfinder's: ${choice.fromViewfinder}), $hold")
        return meter.focusedAt(choice.distance, hold)
    }

    /** Magnification per camera and physical lens (0 = unknown), read once, ahead of the touch (bindToLifecycle). */
    private val lensZooms = ConcurrentHashMap<String, Float>()

    private fun lensZoom(camera: String, lens: String): Float? =
        lensZooms.getOrPut("$camera/$lens") { ZoomPresets.magnificationOf(cameraManager, camera, lens) ?: 0f }.takeIf { it > 0f }

    /** Magnification of the telephotos behind each camera, read once. */
    private val telephotoZooms = ConcurrentHashMap<String, List<Float>>()

    private fun telephotos(camera: String): List<Float> =
        telephotoZooms.getOrPut(camera) { ZoomPresets.telephotoMagnifications(cameraManager, camera) }

    /** Shortest frame duration of the YUV stream at [size] (the stack's capture stream). */
    private fun minFrameDurationNs(chars: CameraCharacteristics, size: Size): Long =
        chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            ?.takeIf { it > 0 } ?: DEFAULT_FRAME_DURATION_NS

    /**
     * 8-bit luma histogram of a YUV frame, 0 = black and 255 = white. It counts the means of
     * [PROBE_BLOCK] px blocks (every second pixel each way): the test frame is short and noisy, and
     * single pixels of a black frame would pass for lit ones. Does not close [image].
     */
    private fun lumaHistogram(image: Image): IntArray {
        val histogram = IntArray(256)
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val line = ByteArray(image.width)
        val sums = IntArray(image.width / PROBE_BLOCK)
        val perBlock = (PROBE_BLOCK / 2) * (PROBE_BLOCK / 2)
        var top = 0
        while (top + PROBE_BLOCK <= image.height) {
            sums.fill(0)
            for (row in top until top + PROBE_BLOCK step 2) {
                buffer.position(row * plane.rowStride)
                buffer.get(line)
                for (x in 0 until sums.size * PROBE_BLOCK step 2) sums[x / PROBE_BLOCK] += line[x].toInt() and 0xFF
            }
            for (sum in sums) histogram[(sum + perBlock / 2) / perBlock]++
            top += PROBE_BLOCK
        }
        return if (image.isFullRange()) histogram else YuvRange.expandLuma(histogram)
    }

    /**
     * Long exposure: keeps the metered brightness (incl. post-RAW boost and the user's exposure
     * compensation) but puts as much of it as possible into time at the base ISO, so each frame
     * is as long as hand-holding allows (motion smears within a frame instead of leaving
     * stepped copies between frames, and noise is lowest). Frames run back to back (frame
     * duration = exposure, or the stream's minimum when the exposure is shorter) and cover
     * about [LONG_EXPOSURE_TARGET_NS]; more frames also average out the residual noise.
     */
    private fun planLongExposure(chars: CameraCharacteristics, meter: Meter, size: Size): StackPlan {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val target = meteredAmount(meter)
        val exposure = (target / isoRange.lower).toLong()
            .coerceAtMost(handheldMaxExposureNs(chars))
            .coerceIn(expRange.lower, expRange.upper)
        val gain = splitSensitivity(chars, target / exposure)

        val minFrameNs = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            ?.takeIf { it > 0 } ?: DEFAULT_FRAME_DURATION_NS
        val frameNs = maxOf(exposure, minFrameNs)
        val frames = ((LONG_EXPOSURE_TARGET_NS + frameNs - 1) / frameNs).toInt()
            .coerceIn(LONG_EXPOSURE_FRAMES_MIN, LONG_EXPOSURE_FRAMES_MAX)
        return StackPlan(exposure, frameNs, gain.iso, gain.boost, gain.digitalGain, frames)
    }

    private fun hasOis(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
            ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    /**
     * Noise reduction for stacked frames: the lightest mode available. Averaging already
     * removes most noise, and HIGH_QUALITY smooths each frame into identical flat 8-bit steps,
     * leaving nothing for the average to dither (the merge shows them as contour bands),
     * smears fine texture, and may lower the frame rate (gaps in a long exposure).
     */
    private fun stackNoiseReduction(chars: CameraCharacteristics): Int {
        // (Night with enough light has none at all: nightNoiseReduction.)
        val modes = chars[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]
            ?: return CaptureRequest.NOISE_REDUCTION_MODE_FAST
        return listOf(
            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
        ).firstOrNull { it in modes } ?: CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
    }

    /**
     * Noise reduction for a Night burst: off where the average of its frames is clean by itself. On the owner's
     * phone even the lightest mode widened edges at 5x from 6.3 to 8.9 px and smeared stone walls.
     */
    private fun nightNoiseReduction(chars: CameraCharacteristics, plan: StackPlan?): Int {
        val off = CaptureRequest.NOISE_REDUCTION_MODE_OFF
        val offered = chars[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.contains(off) == true
        val iso = plan?.iso
        return if (offered && iso != null && NightExposure.averagesClean(iso * (plan.boost ?: 100) / 100.0, plan.frames)) off else stackNoiseReduction(chars)
    }

    private fun captureStack(camera: CameraDevice, kind: StackKind, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val chars = characteristics(camera)
        val size = pickSize(chars, ImageFormat.YUV_420_888, MAX_NIGHT_PIXELS)
        val rotation = outputRotation(chars)
        val location = locationProvider()
        // Hundreds of MB to set up: done while the camera configures its session (see the end).
        val lazyStacker = lazy(LazyThreadSafetyMode.NONE) {
            processor.createNightStacker(size.width, size.height, longExposure = kind == StackKind.LONG_EXPOSURE, zoom = currentZoomRatio)
                .apply { setExposureBias(exposureIndex * (chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toDouble() ?: 0.0)) }
        }
        val stacker by lazyStacker
        // All of this state is touched only on the background handler thread (warm-up, burst
        // and reader callbacks share it). [expected] is set when the burst is planned; frames
        // only arrive afterwards.
        var received = 0
        var dropped = 0
        var expected = kind.fallbackFrames
        var digitalGain = 1f
        var maxMergeGain = Float.MAX_VALUE
        var firstTimestamp = 0L
        var lastTimestamp = 0L
        var shotExif = emptyMap<String, String>()
        // From the plan and the test frame: on a busy phone the burst's results can come in after its last picture.
        var plannedExif = emptyMap<String, String>()
        var done = false
        // Early finish (finishCaptureEarly) and the countdown estimate.
        var stopped = false
        var timing: HandlerThread? = null
        // Night: knows when the last frame was exposed. The merge goes on after that.
        var burstTimer: BurstTimer? = null
        var burstSession: CameraCaptureSession? = null
        var burstStartMs = 0L
        var previewPacer: NightPreviewPacer? = null
        // Debug builds with "Save Night test data" on; otherwise null.
        val testData = if (kind == StackKind.NIGHT) NightTestData.start(context, currentPrefs, size.width, size.height) else null
        val reportStage: (CaptureStage) -> Unit = { stage -> stageListener?.invoke(stage) }
        // Night: the countdown runs since the touch (expectHold); every step from here on tells it
        // how much is really left.
        val hold = if (kind == StackKind.NIGHT) touchedHold ?: newHold(System.nanoTime(), null) else null
        touchedHold = null
        shotZoom = hold?.sameLensZoom
        val viewfinder = hold?.viewfinder
        if (shotZoom != null) Log.i(TAG, "Night: ${shotZoom}x for ${currentZoomRatio}x, to stay on the viewfinder's lens ${viewfinder?.focus?.lens}")
        reportStage(hold?.estimate?.started() ?: CaptureStage(CapturePhase.METERING))

        // Leaving the app while the frames are merged resets the zoom.
        val extraCrop = extraCrop()
        // The viewfinder crops for zoom past the camera's maximum itself, but not for shotZoom.
        val previewCrop = extraCrop / ExtendedZoom.extraCrop(currentZoomRatio, maxHardwareZoom())

        val reader = ImageReader.newInstance(
            size.width, size.height, ImageFormat.YUV_420_888, // Merging a frame takes longer than exposing a short one. With 3 the camera could have to wait for
            // room, and the phone would be held still for the merge.
            if (kind == StackKind.NIGHT) NightHoldLimit.waitingFrames(totalRam) else 3,
        )
        val (texture, warmup) = createWarmupSurface(chars)
        // The merge converts the YUV frames with the same matrix in either color space; P3 frames
        // just need the result tagged P3.
        val p3 = displayP3For(
            chars, if (kind == StackKind.NIGHT) CapturePipeline.NIGHT else CapturePipeline.LONG_EXPOSURE,
            listOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_YUV_420_888),
        )
        // Live view: when the UI offers a preview target (Night), metering and every burst frame
        // also go to it, so the viewfinder keeps moving while CameraX is away.
        val live = attachRecordingPreview(liveViewSize(chars, size), chars)
        val cleanup = {
            stackStopper = null
            cameraLost = null
            shotZoom = null
            reader.close()
            warmup.release()
            texture.release()
            releaseRecordingPreviewSurface()
            if (lazyStacker.isInitialized()) stacker.release()
            timing?.quitSafely()
            testData?.finish()
        }
        val fail = { e: Exception ->
            if (!done) {
                done = true
                testData?.event("capture failed: $e")
                onError(e)
                cleanup()
            }
        }

        // Test data only: takes the test pictures (true: it has started) and then calls maybeFinish again.
        var testSeries: (() -> Boolean)? = null
        var runningSeries: NightTestSeriesCapture? = null
        var heldUntilNs = 0L
        // Merges once every planned frame has arrived or been lost. A lost frame (buffer error,
        // failed request) costs a little noise/smoothness instead of the whole shot.
        val maybeFinish = finish@{
            if (done || runningSeries != null || received + dropped < expected) return@finish
            if (heldUntilNs == 0L) heldUntilNs = System.nanoTime()
            val series = testSeries
            testSeries = null
            if (series != null && !stopped && series()) return@finish
            done = true
            val endNs = burstTimer?.endNs ?: 0L
            // Finished early: the rest of the burst is not needed (its frames are closed unread).
            if (stopped || endNs != 0L) runCatching { burstSession?.abortCaptures() }
            reportStage(CaptureStage(CapturePhase.PROCESSING))
            hold?.let {
                holdFinished(
                    it, complete = !stopped && endNs != 0L && dropped == 0, endNs = if (endNs != 0L) endNs else heldUntilNs,
                    firstFrameMs = ((burstTimer?.firstNs ?: 0L) - it.estimate.startNs).coerceAtLeast(0L) / 1_000_000, frames = "$received frames",
                )
            }
            try {
                Log.i(
                    TAG, "${kind.label}: ${stacker.frameCount} merged, $dropped lost, " +
                        "burst span ${(lastTimestamp - firstTimestamp) / 1_000_000} ms"
                )
                previewPacer?.let {
                    Log.i(TAG, "Night: ${it.count} previews, slowest ${it.slowestMs} ms, added about ${it.delayMs} ms")
                }
                val mergedMs = android.os.SystemClock.elapsedRealtime()
                testData?.run {
                    event("last frame merged, $received received, $dropped lost")
                    value("rotation", rotation)
                    value("min_gain", digitalGain)
                    value("max_gain", maxMergeGain)
                }
                val result = stacker.finish(rotation, digitalGain, maxMergeGain)
                    ?.also { if (p3) ImageTags.tag(it, ImageTags.displayP3) }
                    ?.let { finishBitmap(it, chars, extraCrop) }
                    ?: throw Exception("Merge produced no frames")
                testData?.run {
                    event("photo finished")
                    note(stacker.report())
                    photo(result)
                }
                Log.i(TAG, "${kind.label}: finished in ${android.os.SystemClock.elapsedRealtime() - mergedMs} ms, burst sent ${mergedMs - burstStartMs} ms before it")
                reportProgress(PROGRESS_MERGED)
                val exif = shotExif.ifEmpty { plannedExif }
                val uri = mediaSaver.saveJpeg(result, kind.media, kind.prefix, location, exif = exif, type = kind.type)
                result.recycle()
                if (uri != null) {
                    reportProgress(1f)
                    onSuccess(uri.toString())
                } else {
                    onError(Exception("Failed to save ${kind.label.lowercase()} photo"))
                }
            } catch (e: Throwable) { // also out of memory: the full-size picture is made here
                onError(e as? Exception ?: Exception("${kind.label}: photo not finished", e))
            } finally {
                cleanup()
            }
        }

        // Night's test frame: while set, the next image is measured here instead of being stacked.
        var onProbeFrame: ((Image) -> Unit)? = null

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (done) {
                image.close()
                return@setOnImageAvailableListener
            }
            runningSeries?.let {
                it.image(image) // closes the image
                return@setOnImageAvailableListener
            }
            val probe = onProbeFrame
            if (probe != null) {
                onProbeFrame = null
                probe(image) // closes the image
                return@setOnImageAvailableListener
            }
            burstTimer?.imagesArrived(received + 1)
            testData?.frame(image)
            val mergeStartMs = android.os.SystemClock.elapsedRealtime()
            stacker.addFrame(image) // closes the image
            received++
            reportProgress(PROGRESS_METERED + (STACK_PROGRESS_FRAMES_END - PROGRESS_METERED) * received / expected)
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val left = expected - received - dropped
            // The merge so far, for the viewfinder (Night).
            val pacer = previewPacer
            val show = nightPreviewListener
            val mergeMs = nowMs - mergeStartMs
            if (pacer != null && show != null && left > 0 && received >= NightExposure.UNALIGNED_FRAMES &&
                nightPreviewShown() && pacer.wants(mergeMs, nowMs - burstStartMs)
            ) {
                val upright = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
                stacker.preview(upright, digitalGain, maxMergeGain)?.let { show(cropped(it, previewCrop)) }
                pacer.rendered(android.os.SystemClock.elapsedRealtime() - nowMs, mergeMs)
            }
            maybeFinish()
        }, backgroundHandler)

        // Stop button: merge what has arrived, or the first few frames if it is pressed right
        // away (a merge of one or two frames would only be noise). Runs on the background thread.
        stackStopper = stop@{
            if (done || stopped) return@stop
            stopped = true
            // Frames that are exposed but still wait for the merge cost no more time to hold still.
            val taken = maxOf(received + dropped, burstTimer?.exposed ?: 0)
            expected = taken.coerceAtLeast(STACK_EARLY_STOP_MIN_FRAMES).coerceAtMost(expected)
            Log.i(TAG, "${kind.label}: finishing early with $expected frames ($received received)")
            maybeFinish()
        }

        // No more frames will come, but those that did are handled by now (same thread, in order):
        // they make the photo. Without any, the capture ends here and not at the timeout.
        cameraLost = lost@{ e ->
            if (done) return@lost
            Log.w(TAG, "${kind.label}: camera lost with $received of $expected frames", e)
            if (received == 0) {
                fail(e)
            } else {
                expected = received + dropped
                maybeFinish()
            }
        }

        // runCapture's timeout closes the camera, after which no more frames arrive: free the
        // native accumulator (hundreds of MB at 12 MP) instead of leaking it. Posted after
        // runCapture's own timeout, so it runs second; a merge in progress blocks this thread.
        backgroundHandler?.postDelayed({ fail(java.util.concurrent.TimeoutException("Capture timed out")) }, captureTimeoutMs())

        // Meters on [preview] (the live view, or the offscreen surface), then runs the burst.
        fun meterAndCapture(session: CameraCaptureSession, preview: Surface) {
            val isLive = preview === live
            val night = kind == StackKind.NIGHT
            hold?.let { reportStage(it.estimate.opened(System.nanoTime())) }
            // What the lead-in leaves for the burst.
            fun timeLeftNs(): Long = hold?.estimate?.let { NightHoldLimit.burstLeftNs(it.limitMs, (System.nanoTime() - it.startNs) / 1_000_000) }
                ?: NightHoldLimit.burstLeftNs(NightHoldLimit.SHORTEST_MS, 0L)
            fun metered(metered: Meter) {
                val meter = if (night && metered.result != null) nightFocus(metered, chars) else metered
                var focusHold = meter.hold
                var lockFocus = focusHold == NightFocus.Hold.LOCK // with the first frame, test frame or not
                testData?.run {
                    metered.result?.let { result("metering ended", it) }
                    note("viewfinder: ${hold?.viewfinder}, start ${hold?.start}")
                    event("metered ${meter.exposureNs} ns ISO ${meter.iso} boost ${meter.boost}, focus ${metered.focus} viewfinder $viewfinderFocus -> ${meter.focusDistance} ${meter.hold}")
                    note("zoom $currentZoomRatio${shotZoom?.let { " taken at $it to stay on the viewfinder's lens" } ?: ""}, stream $size, exposure compensation $exposureIndex, camera ${camera.id}, lens listed OIS ${hasOis(chars)}")
                    value("zoom", currentZoomRatio)
                }
                reportProgress(PROGRESS_METERED)
                val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null

                fun request(plan: StackPlan?, adjust: CaptureRequest.Builder.() -> Unit = {}): CaptureRequest =
                    camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        if (isLive) addTarget(preview)
                        applyCommon(this)
                        applyPhotoStabilization(this, chars)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, if (night) nightNoiseReduction(chars, plan) else stackNoiseReduction(chars))
                        // Sharpening is done once, after the merge.
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        // Same white balance for every frame of the stack: Night's is the viewfinder's.
                        val color = viewfinder?.color?.takeIf { canSetColor(chars, viewfinder) }
                        when {
                            color == null -> set(CaptureRequest.CONTROL_AWB_LOCK, true)
                            !(currentPrefs.underwater && underwaterInCamera()) -> color.apply(this) // Underwater sets its own
                        }
                        if (plan != null) {
                            applyStackExposure(this, plan, meter)
                            if (focusHold != NightFocus.Hold.DISTANCE) {
                                holdFocus(this, chars, focusHold, lockNow = lockFocus)
                                lockFocus = false
                            }
                        } else {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                        adjust()
                    }.build()

                // The test pictures after the photo ("Save Night test data"); false when there are none.
                fun takeTestSeries(plan: StackPlan, data: NightTestData): Boolean {
                    val handler = backgroundHandler ?: return false
                    if ((burstTimer?.endNs ?: 0L) != 0L) runCatching { session.abortCaptures() }
                    // Not earlier: asking the camera service would hold up the photo.
                    data.note(focusFacts(chars, meter.focus?.lens))
                    val step = focusStep(chars, meter.focus?.lens, size)
                    val steps = nightTestSteps(chars, meter, step)
                    // In the dark frames as long as the photo's would take too long for a dozen pictures.
                    val exposureNs = minOf(plan.exposureNs, TEST_SERIES_MAX_NS)
                    fun exposed(ns: Long): StackPlan {
                        val gain = splitSensitivity(chars, plan.sensorAmount / ns)
                        return StackPlan(ns, ns, gain.iso, gain.boost, 1f, 1)
                    }
                    val series = NightTestSeriesCapture(
                        session, handler, reader.surface, steps, step, maxOf(exposureNs, minFrameDurationNs(chars, size)), data,
                        request = { one, search ->
                            val short = one.kind == NightTestSeries.Kind.SHORT
                            request(exposed(if (short) exposureNs / NightTestSeries.SHORT_SHARE else exposureNs)) { applyTestStep(this, one, search) }
                        },
                        onDone = {
                            runningSeries = null
                            reportStage(CaptureStage(CapturePhase.PROCESSING))
                            maybeFinish()
                        },
                    )
                    runningSeries = series
                    reportStage(CaptureStage(CapturePhase.TEST_SERIES))
                    series.start()
                    return true
                }

                // Submits the frames of [plan] (null: no manual sensor). A test frame that was
                // kept is already in the stack and counts as the first one.
                fun burst(plan: StackPlan?) {
                    try {
                        if (plan != null) {
                            // Stopped while still metering: only the minimum number of frames.
                            expected = if (stopped) minOf(plan.frames, STACK_EARLY_STOP_MIN_FRAMES) else plan.frames
                            if (night) plannedExif = plannedExif + exposureExif(plan)
                            digitalGain = plan.digitalGain
                            maxMergeGain = plan.maxMergeGain
                            testData?.event("burst planned: $plan")
                            Log.i(
                                TAG, "${kind.label}: metered ${meter.exposureNs}ns ISO ${meter.iso} boost ${meter.boost} -> " +
                                    "${plan.frames} x ${plan.exposureNs}ns (frame ${plan.frameDurationNs}ns) ISO ${plan.iso} " +
                                    "boost ${plan.boost} gain ${plan.digitalGain}..${plan.maxMergeGain}"
                            )
                        }
                        // The stream can be slower than the exposure at this size.
                        val frameNs = maxOf(plan?.frameDurationNs ?: meter.exposureNs ?: 0L, minFrameDurationNs(chars, size))
                        burstSession = session
                        burstStartMs = android.os.SystemClock.elapsedRealtime()
                        if (night) {
                            previewPacer = NightPreviewPacer(frameNs / 1_000_000)
                        }
                        reportStage(
                            hold?.estimate?.burst(System.nanoTime(), expected, frameNs / 1_000_000)
                                ?: CaptureStage(CapturePhase.EXPOSING, expected * frameNs / 1_000_000, System.nanoTime())
                        )
                        if (testData != null && plan != null) testSeries = { takeTestSeries(plan, testData) }
                        val timer = hold?.let { h ->
                            val thread = HandlerThread("NightTiming").also { it.start() }
                            timing = thread
                            BurstTimer(
                                Handler(thread.looper), chars, plan?.exposureNs ?: meter.exposureNs ?: frameNs, h.estimate,
                                NightBurstGate(expected, frameNs, h.estimate.startNs + h.estimate.limitMs * 1_000_000), reportStage,
                                afterwards = if (testData != null && plan != null) CapturePhase.TEST_SERIES else CapturePhase.PROCESSING,
                            ) { exposed, startNs, endNs ->
                                backgroundHandler?.post {
                                    if (done) return@post
                                    if (exposed < expected && !stopped) {
                                        Log.i(TAG, "Night: time is up after $exposed of $expected frames")
                                        expected = exposed
                                    }
                                    val touch = h.estimate.startNs
                                    testData?.event(
                                        "last frame exposed: ${(endNs - touch) / 1_000_000} ms after the touch (first frame from ${(startNs - touch) / 1_000_000} ms, " +
                                            "$exposed frames, $received merged by then, limit ${h.estimate.limitMs} ms)"
                                    )
                                    maybeFinish()
                                }
                            }
                        }
                        burstTimer = timer
                        val state = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                                testData?.result("burst frame", result)
                                val ts = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
                                if (firstTimestamp == 0L) {
                                    firstTimestamp = ts
                                    // A lens may not reach the gain the camera lists: the merge may then
                                    // brighten that much further, or the photo comes out darker than planned.
                                    val share = if (night && plan != null) NightExposure.shortfall(plan.sensorAmount, deliveredAmount(result, plan)) else 1.0
                                    if (share < 1.0) {
                                        maxMergeGain = (maxMergeGain / share).toFloat()
                                        Log.w(TAG, "Night: the camera delivered ${"%.2f".format(Locale.US, share)} of the planned exposure")
                                        testData?.event("the camera delivered $share of the planned exposure")
                                    }
                                    shotExif = exposureExif(result)
                                    val lens = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]
                                    Log.i(TAG, "${kind.label}: lens $lens, zoom $currentZoomRatio, $shotExif")
                                    if (night) {
                                        val focus = "AF mode ${result[CaptureResult.CONTROL_AF_MODE]} state ${result[CaptureResult.CONTROL_AF_STATE]}, " +
                                            "lens at ${result[CaptureResult.LENS_FOCUS_DISTANCE]}, moving ${result[CaptureResult.LENS_STATE] == CaptureResult.LENS_STATE_MOVING}"
                                        Log.i(TAG, "Night: first frame: $focus")
                                        // Its focus and colors came from another lens.
                                        if (meter.focus?.lens != null && lens != null && lens != meter.focus.lens) {
                                            Log.w(TAG, "Night: lens $lens took over from ${meter.focus.lens}")
                                            testData?.event("lens $lens took over from ${meter.focus.lens}")
                                            hold?.let { lensChanges += it.camera to currentZoomRatio }
                                        }
                                    }
                                }
                                lastTimestamp = ts
                            }

                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                if (runningSeries != null) return // left over when the burst ended early
                                Log.w(TAG, "${kind.label} frame failed: ${f.reason} (image captured: ${f.wasImageCaptured()})")
                                // A captured image still arrives at the reader; otherwise count it lost.
                                if (!f.wasImageCaptured()) {
                                    dropped++
                                    maybeFinish()
                                }
                            }

                            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                // A lost live-view buffer costs nothing; only the stack's frames count.
                                if (target != reader.surface || runningSeries != null) return
                                Log.w(TAG, "${kind.label} frame $frameNumber: buffer lost")
                                dropped++
                                maybeFinish()
                            }
                        }
                        val requests = List(expected) { request(plan) }
                        val background = backgroundHandler
                        if (timer != null && background != null) {
                            session.captureBurst(requests, timer.callback(background, state), timer.handler)
                        } else {
                            session.captureBurst(requests, state, background)
                        }
                    } catch (e: Exception) {
                        fail(e)
                    }
                }

                // Night: one short frame, as bright as the planned ones, is measured before the
                // burst. AE's answer is the viewfinder's brightness, and in a dark room that is a
                // frame of 0-2 code values, which no merge can brighten: the plan is raised then
                // ([brighten]). It isn't merged, but costs a fraction of a burst frame, and the lens
                // and its stabilizer reach their positions meanwhile. A second one is only shot when
                // the first is too black to say how much is missing, or the lens still moves.
                fun checkLight(plan: NightExposure.Plan, brighten: Double, round: Int) {
                    val check = NightExposure.checkFrame(plan, nightLimits(chars, size, camera.id, meter.focus?.lens))
                    val evBias = exposureIndex * (chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toDouble() ?: 0.0)
                    var lensMoves = false
                    var reported = false
                    var whenReported: (() -> Unit)? = null
                    fun go(wanted: Double) {
                        val total = if (wanted >= NightExposure.PROBE_TOLERANCE) brighten * wanted else brighten
                        // The viewfinder's auto-exposure gives up long before the light does.
                        if (total > 1.0 && meter.exposureNs != null && meter.iso != null) hold?.run {
                            val seen = NightExposure.Metered(meter.exposureNs, meter.iso, meter.boost)
                            estimate.darker(NightHoldLimit.ms(seen, viewfinder?.fNumber, total))
                        }
                        val next = planNight(chars, meter, size, total, timeLeftNs())
                        val again = !stopped && round < NIGHT_PROBE_ROUNDS && (wanted >= NightExposure.MAX_BRIGHTEN || lensMoves)
                        Log.i(
                            TAG, "Night: test frame $round (${check.exposureNs}ns ISO ${check.iso} boost ${check.boost}) " +
                                "wants x${"%.2f".format(Locale.US, wanted)}, lens moves $lensMoves${if (again) " -> again" else ""}"
                        )
                        testData?.event("test frame $round with $check wants x$wanted, lens moves $lensMoves")
                        if (again) {
                            hold?.let { reportStage(it.estimate.lightRepeated(System.nanoTime(), check.exposureNs / 1_000_000 + NightHoldLimit.BURST_START_MS)) }
                            checkLight(next, total, round + 1)
                        } else {
                            burst(stackPlan(next))
                        }
                    }
                    onProbeFrame = { image ->
                        var wanted = 1.0
                        try {
                            val histogram = lumaHistogram(image)
                            wanted = NightExposure.brightenFor(histogram, evBias)
                            testData?.histogram("test frame $round", histogram)
                        } catch (e: Exception) {
                            Log.w(TAG, "Night: test frame not measured", e)
                        } finally {
                            image.close()
                        }
                        // What the lens did comes with the result: usually before the picture, else right after it.
                        if (reported) {
                            go(wanted)
                        } else {
                            val once = { whenReported?.let { whenReported = null; it() }; Unit }
                            whenReported = { go(wanted) }
                            backgroundHandler?.postDelayed(once, PROBE_RESULT_MS) ?: once()
                        }
                    }
                    val lost = {
                        if (onProbeFrame != null) {
                            onProbeFrame = null
                            burst(stackPlan(plan))
                        }
                    }
                    try {
                        val frame = StackPlan(check.exposureNs, check.exposureNs, check.iso, check.boost, 1f, 1)
                        session.capture(request(frame), object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                                testData?.result("test frame $round", result)
                                lensMoves = result[CaptureResult.LENS_STATE] == CaptureResult.LENS_STATE_MOVING
                                // It had started to search again: back to where it was in focus.
                                if (focusHold == NightFocus.Hold.LOCK && result[CaptureResult.CONTROL_AF_STATE] == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                                    focusHold = NightFocus.Hold.DISTANCE
                                    Log.i(TAG, "Night: focus lost before it was locked, back to ${meter.focusDistance}")
                                    testData?.event("focus lost before it was locked, back to ${meter.focusDistance}")
                                }
                                plannedExif = exposureExif(result)
                                reported = true
                                whenReported?.let { whenReported = null; it() }
                            }

                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                if (!f.wasImageCaptured()) lost()
                            }

                            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                if (target == reader.surface) lost()
                            }
                        }, backgroundHandler)
                    } catch (e: Exception) {
                        fail(e)
                    }
                }

                try {
                    when {
                        !manual -> burst(null)
                        !night -> burst(planLongExposure(chars, meter, size))
                        // One frame more than planned instead of the test frame: should the lens still be
                        // moving in the first ones, the merge picks a sharp one as its reference.
                        stopped || hold?.start == NightStart.AT_ONCE ->
                            burst(stackPlan(planNight(chars, meter, size, 1.0, timeLeftNs())).let { it.copy(frames = it.frames + 1) })
                        else -> checkLight(planNight(chars, meter, size, 1.0, timeLeftNs()), 1.0, 1)
                    }
                } catch (e: Exception) {
                    fail(e)
                }
            }

            val ready = if (night && hold?.start != NightStart.METERING) fromViewfinder(chars, viewfinder) else null
            if (ready != null) {
                Log.i(TAG, "Night: starts from the viewfinder: ${ready.exposureNs}ns ISO ${ready.iso} boost ${ready.boost}, focus ${ready.focusDistance}, ${ready.focus}")
                metered(ready)
            } else if (night) {
                // Night doesn't wait out a pinned AE: its test frame measures what AE left open.
                warmUp(
                    camera, session, preview, timeoutMs = NIGHT_METER_MS, longExposureMetering = true, stopWhenPinned = true,
                    viewfinder = viewfinder?.metered, tapExtraMs = NIGHT_TAP_EXTRA_MS, onReady = ::metered,
                )
            } else {
                warmUp(camera, session, preview, longExposureMetering = true, onReady = ::metered)
            }
        }

        // With the live view when the UI offers one; if the camera rejects that session, again
        // with the offscreen surface.
        fun start(preview: Surface) {
            val sessionFailed = { cause: Exception? ->
                if (preview === live) {
                    Log.w(TAG, "${kind.label} session with live view failed; capturing without it", cause)
                    start(warmup)
                } else {
                    fail(cause ?: Exception("${kind.label} session configuration failed"))
                }
            }
            try {
                createSession(
                    camera, listOf(preview, reader.surface),
                    onConfigured = { session -> meterAndCapture(session, preview) },
                    onFailed = { sessionFailed(null) },
                    displayP3 = p3,
                )
            } catch (e: Exception) {
                sessionFailed(e)
            }
        }
        start(live ?: warmup)
        if (!done) stacker.frameCount // sets it up, see above
    }

    /**
     * Stream size for a stack's live view: the shape of the [capture] size (the view center-crops
     * like the photo is cropped), no larger than a guaranteed preview stream.
     */
    private fun liveViewSize(chars: CameraCharacteristics, capture: Size): Size {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            .filter { it.width <= 1440 && it.height <= 1080 }
        val aspect = capture.width.toFloat() / capture.height
        return sizes.filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }
            .maxByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
            ?: Size(640, 480)
    }

    /**
     * Follows a Night burst's exposures on a thread of its own ([handler]): the camera thread is busy
     * merging and would notice late that the last frame is in. Ends the hold through [gate] and reports
     * the time left. [onEnd] (on [handler]) gets the number of frames, when the first started to expose and when
     * the last was exposed.
     */
    private class BurstTimer(
        val handler: Handler,
        chars: CameraCharacteristics,
        private val exposureNs: Long,
        private val estimate: NightHoldEstimate,
        private val gate: NightBurstGate,
        private val report: (CaptureStage) -> Unit,
        /** What follows the last frame. */
        private val afterwards: CapturePhase,
        private val onEnd: (exposed: Int, firstNs: Long, endNs: Long) -> Unit,
    ) {
        /** Frame timestamps then follow SystemClock.elapsedRealtimeNanos. */
        private val realtime = chars[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

        /** System.nanoTime when the first frame started to expose, and when the last was exposed; 0 until then. */
        @Volatile var firstNs = 0L
            private set
        @Volatile var endNs = 0L
            private set
        /** Frames exposed so far. */
        @Volatile var exposed = 0
            private set
        private var firstFrame = -1L // reports come in the order of the frames
        private var ended = false

        init {
            val leftMs = estimate.limitMs - (System.nanoTime() - estimate.startNs) / 1_000_000
            handler.postDelayed({ if (!ended && gate.timeUp(System.nanoTime())) end() }, leftMs.coerceAtLeast(0L) + NightBurstGate.TOLERANCE_NS / 1_000_000)
        }

        /** Passes everything on to [state] on [background], and takes the times itself. */
        fun callback(background: Handler, state: CameraCaptureSession.CaptureCallback) = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                val now = System.nanoTime()
                // How long ago the exposure started; some cameras tell late.
                val agoNs = if (realtime) (android.os.SystemClock.elapsedRealtimeNanos() - timestamp).coerceIn(0L, exposureNs) else 0L
                if (firstNs == 0L) firstNs = now - agoNs
                handler.postDelayed({ exposed(frameNumber) }, (exposureNs - agoNs) / 1_000_000 + SENSOR_READOUT_MS)
            }

            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                exposed(result.frameNumber)
                background.post { state.onCaptureCompleted(s, r, result) }
            }

            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                exposed(f.frameNumber)
                background.post { state.onCaptureFailed(s, r, f) }
            }

            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                background.post { state.onCaptureBufferLost(s, r, target, frameNumber) }
            }
        }

        /** [count] pictures of the burst are here: on a busy phone they can overtake the reports about them. */
        fun imagesArrived(count: Int) {
            handler.post { while (!ended && gate.exposed < count) frameExposed() }
        }

        /** The frame's exposure is over: from its start time, or from its result, whichever comes first. */
        private fun exposed(frameNumber: Long) {
            if (firstFrame < 0L) firstFrame = frameNumber
            while (!ended && gate.exposed <= frameNumber - firstFrame) frameExposed()
        }

        private fun frameExposed() {
            val now = System.nanoTime()
            val left = gate.frameExposed(now)
            exposed = gate.exposed
            val stage = estimate.frame(now, left)
            if (left == 0) end() else report(stage)
        }

        private fun end() {
            ended = true
            // The phone may move from here on; the rest of the merge doesn't need it.
            report(CaptureStage(afterwards))
            endNs = System.nanoTime()
            if (firstNs == 0L) firstNs = endNs
            onEnd(gate.exposed, firstNs, endNs)
        }
    }

    /** What the camera says it exposed a frame with (ns x ISO, boost included), null if it doesn't. */
    private fun deliveredAmount(result: CaptureResult, plan: StackPlan): Double? {
        val exposure = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return null
        val iso = result[CaptureResult.SENSOR_SENSITIVITY] ?: return null
        val boost = if (plan.boost == null) 100 else result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: return null
        return exposure.toDouble() * iso * boost / 100.0
    }

    /** What one frame of a stack was shot with, as EXIF attributes for the merged photo. */
    private fun exposureExif(result: CaptureResult): Map<String, String> = buildMap {
        result[CaptureResult.SENSOR_EXPOSURE_TIME]?.let(ExposureExif::seconds)?.let { put("ExposureTime", it) }
        result[CaptureResult.SENSOR_SENSITIVITY]?.let { iso ->
            val boost = result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
            // The tag is 16 bits wide.
            put("ISOSpeedRatings", (iso.toLong() * boost / 100).coerceAtMost(65_535).toString())
        }
        result[CaptureResult.LENS_APERTURE]?.let { put("FNumber", it.toString()) }
        result[CaptureResult.LENS_FOCAL_LENGTH]?.let { put("FocalLength", "${(it * 1000).toLong()}/1000") }
    }

    /** What the frames of [plan] should be shot with. */
    private fun exposureExif(plan: StackPlan): Map<String, String> = buildMap {
        ExposureExif.seconds(plan.exposureNs)?.let { put("ExposureTime", it) }
        put("ISOSpeedRatings", (plan.iso.toLong() * (plan.boost ?: 100) / 100).coerceAtMost(65_535).toString())
    }

    /** Keeps the lens where the session's own autofocus has it. [lockNow]: with this frame. */
    private fun holdFocus(builder: CaptureRequest.Builder, chars: CameraCharacteristics, hold: NightFocus.Hold, lockNow: Boolean) {
        if (hold == NightFocus.Hold.LOCKED) {
            // The mode and spot of the tap's scan: another mode would let go of the lens.
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            tapMetering(chars)?.let { builder[CaptureRequest.CONTROL_AF_REGIONS] = arrayOf(it.region) }
        } else {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if (lockNow) builder[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
        }
    }

    // Test pictures after a Night photo (debug builds with "Save Night test data" on, NightTestSeries).

    private fun physicalChars(chars: CameraCharacteristics, lens: String?): CameraCharacteristics =
        lens?.let { runCatching { cameraManager.getCameraCharacteristics(it) }.getOrNull() } ?: chars

    /** Lens step of the test pictures for the lens in use, as large on the picture for every lens. */
    private fun focusStep(chars: CameraCharacteristics, lens: String?, size: Size): Float {
        val own = physicalChars(chars, lens)
        val sensorMm = own[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width
        return NightTestSeries.focusStep(
            own[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull(),
            own[CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES]?.minOrNull(), sensorMm?.let { it / size.width },
        )
    }

    private fun nightTestSteps(chars: CameraCharacteristics, meter: Meter, step: Float): List<NightTestSeries.Step> = NightTestSeries.steps(
        chosen = meter.focusDistance, step = step, nearest = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
        autofocus = chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true,
        continuous = chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true,
        photoNoiseReduction = stackNoiseReduction(chars),
        noiseReductions = chars[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.toList().orEmpty(),
    )

    private fun applyTestStep(builder: CaptureRequest.Builder, step: NightTestSeries.Step, search: Boolean) {
        builder[CaptureRequest.NOISE_REDUCTION_MODE] = step.noiseReduction
        builder[CaptureRequest.EDGE_MODE] = step.edge
        builder[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
        if (step.kind == NightTestSeries.Kind.CONTINUOUS) {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        } else if (step.kind == NightTestSeries.Kind.AUTOFOCUS) {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            if (search) builder[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
        } else {
            step.focus?.let { applyLockedFocus(builder, it) }
        }
    }

    /** What the lens can do, for the test data. */
    private fun focusFacts(chars: CameraCharacteristics, lens: String?): String = listOf("camera" to chars, "lens $lens" to physicalChars(chars, lens)).joinToString("; ") { (name, c) ->
        "$name: focus calibration ${c[CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION]}, nearest ${c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE]}, " +
            "hyperfocal ${c[CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE]}, sensor ${c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]} ${c[CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE]}, " +
            "noise reduction ${c[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.toList()}, edge ${c[CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES]?.toList()}"
    }

    /** Applies [plan] (AE off). The post-RAW boost is always set explicitly when supported. */
    private fun applyStackExposure(builder: CaptureRequest.Builder, plan: StackPlan, meter: Meter) {
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureNs)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, plan.frameDurationNs)
        plan.boost?.let { builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        meter.focusDistance?.let {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
    }

    // ---------------------------------------------------------------------
    // Zoom Enhance burst
    // ---------------------------------------------------------------------

    /**
     * Zoom Enhance's burst (multi-frame super-resolution, see [ZoomBurst]): meters on an
     * offscreen surface like the stacks, then shoots one full-size JPEG with the camera's own
     * processing (the photo that is saved) and right after it [ZoomBurst.FRAMES] short YUV frames
     * of the zoomed crop (stream about the merge grid, [ZoomBurst.plan]) with AE, AF and AWB locked,
     * ISP noise reduction minimal and sharpening off (the merge sharpens once), and streams them
     * into a [ZoomBurstMerger] on the camera thread. [onCaptured] gets the merger and the JPEG
     * once every frame has arrived or been lost, after the camera is closed; the caller finishes
     * the merge and saves (it owns the merger then). Without the JPEG the burst fails.
     * [digitalZoom] is the zoom past the lens stop. [onTaken] (camera thread): the photo's exposure began.
     */
    fun captureZoomBurst(
        digitalZoom: Float, onCaptured: (ZoomBurstMerger, ByteArray) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit,
    ) {
        // Set on the camera thread before the first frame; handed over only on success.
        var merger: ZoomBurstMerger? = null
        var photo: ByteArray? = null
        runCapture(
            onSuccess = {
                val m = merger
                val p = photo
                if (m != null && p != null) {
                    onCaptured(m, p)
                } else {
                    m?.release()
                    onError(Exception("Zoom burst produced no photo"))
                }
            },
            onError = { e ->
                merger?.release()
                onError(e)
            },
        ) { camera, ok, err -> zoomBurst(camera, digitalZoom, { merger = it }, { photo = it }, ok, err, onTaken) }
    }

    private fun zoomBurst(
        camera: CameraDevice,
        digitalZoom: Float,
        onMerger: (ZoomBurstMerger) -> Unit,
        onPhoto: (ByteArray) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
        onTaken: () -> Unit,
    ) {
        val chars = characteristics(camera)
        // The photo is an ordinary 12 MP still; the burst stream only needs the crop's detail.
        val photo = pickSize(chars, ImageFormat.JPEG, MAX_NIGHT_PIXELS)
        val cameraMaxZoom = chars[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]?.upper ?: currentZoomRatio
        val plan = ZoomBurst.plan(photo.width, photo.height, digitalZoom, currentZoomRatio, cameraMaxZoom)
        val size = pickSize(chars, ImageFormat.YUV_420_888, plan.streamMaxPixels)
        val merger = ZoomBurstMerger(plan, outputRotation(chars), photoAspect())
        if (!merger.isValid) {
            onError(Exception("Zoom burst: merge not available"))
            return
        }
        onMerger(merger)
        // Touched only on the background handler thread (session, reader and timer callbacks).
        var received = 0
        var dropped = 0
        var done = false
        var photoDone = false
        val expected = plan.frames
        val tap = tapMetering(chars)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        val photoReader = ImageReader.newInstance(photo.width, photo.height, ImageFormat.JPEG, 1)
        val (texture, warmup) = createWarmupSurface(chars)
        val cleanup = {
            reader.close()
            photoReader.close()
            warmup.release()
            texture.release()
        }
        val fail = { e: Exception ->
            if (!done) {
                done = true
                cleanup()
                onError(e)
            }
        }
        val maybeFinish = finish@{
            if (done || !photoDone || received + dropped < expected) return@finish
            done = true
            cleanup()
            Log.i(TAG, "Zoom burst: $received frames ($dropped lost) at ${size.width}x${size.height} -> grid ${plan.gridWidth}x${plan.gridHeight}, photo ${photo.width}x${photo.height}")
            if (received == 0) onError(Exception("Zoom burst: every frame was lost")) else onSuccess("")
        }
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (done) {
                image.close()
                return@setOnImageAvailableListener
            }
            if (!merger.addFrame(image)) dropped++ else received++ // closes the image
            reportProgress(PROGRESS_METERED + (STACK_PROGRESS_FRAMES_END - PROGRESS_METERED) * (received + dropped) / expected)
            maybeFinish()
        }, backgroundHandler)
        photoReader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bytes = image.use { ByteArray(it.planes[0].buffer.remaining()).also { b -> it.planes[0].buffer.get(b) } }
            if (done) return@setOnImageAvailableListener
            onPhoto(bytes)
            photoDone = true
            maybeFinish()
        }, backgroundHandler)
        // runCapture's own timeout closes the camera; this frees the readers too (posted later, runs second).
        backgroundHandler?.postDelayed({ fail(java.util.concurrent.TimeoutException("Zoom burst timed out")) }, CAPTURE_TIMEOUT_MS)

        try {
            createSession(
                camera, listOf(warmup, reader.surface, photoReader.surface),
                onConfigured = { session ->
                    warmUp(camera, session, warmup) { meter ->
                        reportProgress(PROGRESS_METERED)
                        try {
                            val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null
                            val stackPlan = if (manual) {
                                val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
                                val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
                                val e = ZoomBurst.exposure(
                                    meter.exposureNs!!, meter.iso!!, ZoomBurst.maxExposureNs(currentZoomRatio, hasOis(chars)),
                                    isoRange.lower..isoRange.upper, expRange.lower..expRange.upper,
                                )
                                StackPlan(e.exposureNs, maxOf(e.exposureNs, minFrameDurationNs(chars, size)), e.iso, meter.boost, 1f, expected)
                            } else {
                                null
                            }
                            Log.i(
                                TAG, "Zoom burst: ${currentZoomRatio}x (${digitalZoom}x digital), metered ${meter.exposureNs}ns " +
                                    "ISO ${meter.iso} -> ${stackPlan?.let { "${it.exposureNs}ns ISO ${it.iso}" } ?: "AE lock"}"
                            )
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(reader.surface)
                                applyCommon(this)
                                applyPhotoStabilization(this, chars)
                                set(CaptureRequest.NOISE_REDUCTION_MODE, stackNoiseReduction(chars))
                                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                if (stackPlan != null) applyStackExposure(this, stackPlan, meter) else set(CaptureRequest.CONTROL_AE_LOCK, true)
                            }.build()
                            // First, closest to the shutter press: what a single photo would be.
                            val still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(photoReader.surface)
                                applyCommon(this)
                                applyPhotoStabilization(this, chars)
                                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                                tap?.let { applyTapMetering(this, chars, it) }
                                lockedFocus(chars)?.let { applyLockedFocus(this, it) }
                            }.build()
                            session.captureBurst(listOf(still) + List(expected) { request }, object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                                    if (r === still) onTaken()
                                }

                                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                    // A captured image still arrives at the reader; otherwise count it lost.
                                    if (f.wasImageCaptured()) return
                                    if (r === still) {
                                        fail(Exception("Zoom burst: the photo failed (${f.reason})"))
                                        return
                                    }
                                    dropped++
                                    maybeFinish()
                                }

                                override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                    if (target == photoReader.surface) fail(Exception("Zoom burst: the photo was lost"))
                                    if (target != reader.surface) return
                                    dropped++
                                    maybeFinish()
                                }
                            }, backgroundHandler)
                        } catch (e: Exception) {
                            fail(e)
                        }
                    }
                },
                onFailed = { fail(Exception("Zoom burst session configuration failed")) },
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    // ---------------------------------------------------------------------
    // HDR
    // ---------------------------------------------------------------------

    private fun captureHdr(camera: CameraDevice, onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit) {
        val chars = characteristics(camera)
        val size = pickSize(chars, ImageFormat.JPEG, MAX_HDR_PIXELS)
        val rotation = outputRotation(chars)
        val location = locationProvider()
        // Short of memory: the frames are merged at the size of the fallback below, right away.
        val light = currentPrefs.limits.hdr == FeatureLevel.LIGHT
        // Frames by bracket index, so a missing one can't shift the order fusion expects.
        val frames = arrayOfNulls<Bitmap>(HDR_EV_STOPS.size)
        // The JPEG of a frame there was no memory to decode, and its bracket index.
        var spare: Pair<Int, ByteArray>? = null
        // Brackets accounted for: images that arrived plus frames reported lost.
        var received = 0
        // Merging runs once: when every bracket is accounted for, or from the watchdog with
        // what arrived. All of this runs on the background handler thread.
        val finished = AtomicBoolean(false)

        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, HDR_EV_STOPS.size)
        val (texture, warmup) = createWarmupSurface(chars)
        // Fusion, rotation and cropping keep the frames' color space, so P3 stays tagged P3.
        val p3 = displayP3For(chars, CapturePipeline.HDR, listOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_JPEG))
        val cleanup = {
            reader.close()
            warmup.release()
            texture.release()
            frames.forEach { it?.recycle() }
            frames.fill(null)
        }

        fun mergeAndSave(why: String) {
            if (!finished.compareAndSet(false, true)) return
            val got = frames.filterNotNull()
            Log.i(TAG, "HDR: merging ${got.size}/${HDR_EV_STOPS.size} frames ($why)")
            try {
                val uri = if (HdrBracket.preferSpare(got.size, spare?.first, HDR_EV_STOPS.size)) {
                    Log.w(TAG, "HDR: no memory to merge; saving one frame as the camera made it")
                    mediaSaver.saveCameraJpeg(java.nio.ByteBuffer.wrap(spare!!.second), MediaKind.PHOTO, "HDR", location, rotation)
                } else try {
                    val fused = when (HdrBracket.mergeFor(got.size)) {
                        HdrBracket.Merge.FUSE -> fuseWithFallback(got)
                        HdrBracket.Merge.SINGLE -> got[0].copy(Bitmap.Config.ARGB_8888, true)
                        HdrBracket.Merge.NONE -> throw Exception("HDR: the camera returned no frames")
                    }
                    reportProgress(PROGRESS_MERGED)
                    val upright = finishBitmap(rotate(fused, rotation), chars)
                    mediaSaver.saveJpeg(upright, MediaKind.PHOTO, "HDR", location).also { upright.recycle() }
                } catch (e: OutOfMemoryError) {
                    // The normal exposure needs no more memory: it is turned by its EXIF tag.
                    Log.e(TAG, "HDR: out of memory; saving the normal exposure only", e)
                    val keep = got[HdrBracket.fallbackFrameIndex(got.size)]
                    got.forEach { if (it !== keep) it.recycle() }
                    mediaSaver.saveJpeg(keep, MediaKind.PHOTO, "HDR", location, rotationDegrees = rotation)
                }
                if (uri != null) {
                    reportProgress(1f)
                    onSuccess(uri.toString())
                } else {
                    onError(Exception("Failed to save HDR photo"))
                }
            } catch (e: Exception) {
                Log.e(TAG, "HDR failed", e)
                onError(e)
            } finally {
                cleanup()
            }
        }

        fun frameLost(why: String) {
            received++
            if (HdrBracket.allAccountedFor(received, HDR_EV_STOPS.size)) mergeAndSave(why)
        }

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bitmap = image.use {
                try {
                    decodeJpeg(it)?.let { b -> if (light) shrinkForMerge(b) else b }?.also { b -> if (p3) ImageTags.tag(b, ImageTags.displayP3) }
                } catch (e: OutOfMemoryError) {
                    Log.e(TAG, "HDR: no memory to decode frame $received", e)
                    if (HdrBracket.keepAsSpare(received, spare?.first, HDR_EV_STOPS.size)) {
                        spare = jpegBytes(it)?.let { jpeg -> received to jpeg }
                    }
                    null
                }
            }
            if (finished.get()) {
                bitmap?.recycle()
                return@setOnImageAvailableListener
            }
            // JPEGs of a burst arrive in request order.
            if (bitmap != null && received < frames.size) frames[received] = bitmap else bitmap?.recycle()
            received++
            // Fusion is the slow part of HDR, so frames only fill part of the ring.
            val counted = received.coerceAtMost(HDR_EV_STOPS.size)
            reportProgress(PROGRESS_METERED + (HDR_PROGRESS_FRAMES_END - PROGRESS_METERED) * counted / HDR_EV_STOPS.size)
            if (HdrBracket.allAccountedFor(received, HDR_EV_STOPS.size)) mergeAndSave("all frames")
        }, backgroundHandler)

        createSession(camera, listOf(warmup, reader.surface), displayP3 = p3, onConfigured = { session ->
            warmUp(camera, session, warmup) { meter ->
                reportProgress(PROGRESS_METERED)
                try {
                    val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null
                    Log.i(TAG, "HDR: bursting ${HDR_EV_STOPS.size} frames, ${if (manual) "manual" else "AE compensation"} brackets")
                    val requests = HDR_EV_STOPS.map { ev ->
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(reader.surface)
                            applyCommon(this)
                            applyPhotoStabilization(this, chars)
                            if (manual) {
                                applyBracketExposure(this, chars, meter, ev)
                            } else {
                                val step = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: (1f / 3f)
                                val range = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(-6, 6)
                                // Bracket around the user's brightness setting, not around 0.
                                set(
                                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                                    (exposureIndex + Math.round(ev / step)).coerceIn(range.lower, range.upper)
                                )
                            }
                        }.build()
                    }
                    session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                            if (r === requests.first()) onTaken()
                        }

                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            // Only a lost image matters: failed metadata with the image captured
                            // still delivers the JPEG (CamX drivers fail metadata routinely).
                            Log.w(TAG, "HDR frame failed: reason ${f.reason}, image captured ${f.wasImageCaptured()}")
                            if (!f.wasImageCaptured()) frameLost("frames lost")
                        }

                        override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                            Log.w(TAG, "HDR frame buffer lost")
                            frameLost("buffer lost")
                        }
                    }, backgroundHandler)
                    // Never wait out the 30 s capture timeout: merge whatever arrived in time.
                    backgroundHandler?.postDelayed(
                        { mergeAndSave("watchdog") },
                        HdrBracket.watchdogMs(manual, HDR_MAX_EXPOSURE_NS, HDR_EV_STOPS.size),
                    )
                } catch (e: Exception) {
                    if (finished.compareAndSet(false, true)) {
                        onError(e)
                        cleanup()
                    }
                }
            }
        }, onFailed = {
            if (finished.compareAndSet(false, true)) {
                onError(Exception("HDR session configuration failed"))
                cleanup()
            }
        })
    }

    /**
     * Fuses HDR brackets without failing the shot: full size first; if that fails (Mertens needs
     * several hundred MB at 8 MP, so OpenCV can run out of memory) at about
     * [HdrBracket.FALLBACK_PIXELS]; as a last resort the normal (middle) exposure on its own.
     */
    private fun fuseWithFallback(frames: List<Bitmap>): Bitmap {
        val start = System.currentTimeMillis()
        fuseOrNull(frames)?.let {
            Log.i(TAG, "HDR: fused at full size in ${System.currentTimeMillis() - start} ms")
            return it
        }
        HdrBracket.fallbackSize(frames[0].width, frames[0].height)?.let { (w, h) ->
            val small = frames.map { Bitmap.createScaledBitmap(it, w, h, true) }
            try {
                fuseOrNull(small)?.let {
                    Log.w(TAG, "HDR: full-size fusion failed; fused at ${w}x$h in ${System.currentTimeMillis() - start} ms")
                    return it
                }
            } finally {
                small.forEach { it.recycle() }
            }
        }
        Log.w(TAG, "HDR: fusion failed; saving the normal exposure only")
        return frames[HdrBracket.fallbackFrameIndex(frames.size)].copy(Bitmap.Config.ARGB_8888, true)
    }

    /** A bracket frame at about [HdrBracket.FALLBACK_PIXELS] (or itself when it isn't larger). */
    private fun shrinkForMerge(frame: Bitmap): Bitmap {
        val (w, h) = HdrBracket.fallbackSize(frame.width, frame.height) ?: return frame
        return Bitmap.createScaledBitmap(frame, w, h, true).also { if (it !== frame) frame.recycle() }
    }

    private fun fuseOrNull(frames: List<Bitmap>): Bitmap? = try {
        processor.fuseHdrFrames(frames)
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "HDR: no memory to fuse ${frames[0].width}x${frames[0].height}", e)
        null
    }

    /** Sets a manual exposure [ev] stops away from the metered exposure. */
    private fun applyBracketExposure(builder: CaptureRequest.Builder, chars: CameraCharacteristics, meter: Meter, ev: Float) {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val target = meter.exposureNs!! * Math.pow(2.0, ev.toDouble())
        val exposure = target.toLong().coerceAtMost(HDR_MAX_EXPOSURE_NS).coerceIn(expRange.lower, expRange.upper)
        // Make up for clamped exposure time with gain.
        val iso = (meter.iso!! * (target / exposure)).toInt().coerceIn(isoRange.lower, isoRange.upper)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, exposure)
        // Keep AE's post-RAW boost, or the 0 EV frame comes out darker than the metered exposure.
        if (chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE] != null) {
            meter.boost?.let { builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        }
        meter.focusDistance?.let {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
    }

    // ---------------------------------------------------------------------
    // Still capture (RAW + JPEG / manual controls)
    // ---------------------------------------------------------------------

    private val rawFallback = RawFallback()
    @Volatile private var rawSkippedListener: (() -> Unit)? = null

    override fun setOnRawSkippedListener(listener: () -> Unit) {
        rawSkippedListener = listener
    }

    /** RAW + JPEG has failed at this lens and zoom before: take a JPEG right away. */
    fun skipsRaw(): Boolean {
        val zoom = currentZoomRatio
        if (zoom >= 1f) return false
        val id = findCameraId(currentCameraSelector) ?: return false
        return synchronized(rawFallback) { rawFallback.skipsRaw(id, zoom) }
    }

    private fun captureStill(camera: CameraDevice, onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit) {
        val chars = characteristics(camera)
        // The camera's own JPEG is saved as is when it already has the viewfinder's shape;
        // otherwise (the full-screen and square ratios) it is cropped in finishJpeg. The DNG keeps the
        // whole sensor: RAW editors crop.
        val jpegSize = pickSize(chars, ImageFormat.JPEG, Long.MAX_VALUE, preferExact = true)
        val wantRaw = currentPrefs.saveMode == ImageSaveMode.RAW_JPEG && supportsRaw(chars)
        val rawSize = if (wantRaw) pickSize(chars, ImageFormat.RAW_SENSOR, Long.MAX_VALUE, aspect = null) else null
        val location = locationProvider()
        val tap = tapMetering(chars)

        val jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 1)
        val rawReader = rawSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 1) }
        val (texture, warmup) = createWarmupSurface(chars)
        val p3 = displayP3For(
            chars, CapturePipeline.RAW_STILL,
            listOfNotNull(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_JPEG, rawSize?.let { PhotoColor.FORMAT_RAW_SENSOR }),
        )

        var jpegUri: String? = null
        var rawImage: Image? = null
        var rawResult: TotalCaptureResult? = null
        var rawDone = rawReader == null
        var rawDeadline: Runnable? = null
        val cleanup = {
            rawDeadline?.let { backgroundHandler?.removeCallbacks(it) }
            jpegReader.close()
            rawReader?.close()
            warmup.release()
            texture.release()
        }
        // Runs on the background handler thread only.
        val maybeFinish = {
            val img = rawImage
            val res = rawResult
            if (!rawDone && img != null && res != null) {
                saveDng(chars, img, res, rotation = outputRotation(chars), location = location)
                rawDone = true
            }
            val uri = jpegUri
            if (rawDone && uri != null) {
                onSuccess(uri)
                cleanup()
            }
        }

        jpegReader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val camBytes = image.use { ByteArray(it.planes[0].buffer.remaining()).also { b -> it.planes[0].buffer.get(b) } }
            // A P3 JPEG without a profile would be read as sRGB: saved as is or decoded, it gets one.
            val bytes = if (p3) ImageTags.ensureDisplayP3Profile(camBytes) else camBytes
            val uri = try {
                finishJpeg(bytes, jpegSize, chars, location)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to crop photo", e)
                null
            }
            if (uri == null) {
                cleanup()
                onError(Exception("Failed to save photo"))
                return@setOnImageAvailableListener
            }
            jpegUri = uri.toString()
            maybeFinish()
        }, backgroundHandler)

        rawReader?.setOnImageAvailableListener({ r ->
            rawImage = r.acquireNextImage()
            maybeFinish()
        }, backgroundHandler)

        // Some cameras accept the request and never deliver the photo (RawFallback).
        val zoom = currentZoomRatio
        if (rawReader != null) rawDeadline = Runnable {
            synchronized(rawFallback) { rawFallback.stalled(camera.id, zoom) }
            val uri = jpegUri
            Log.w(TAG, "RAW + JPEG: no ${if (uri != null) "RAW" else "photo"} from camera ${camera.id} at ${zoom}x, giving up on it")
            cleanup()
            if (uri != null) {
                onSuccess(uri)
                rawSkippedListener?.invoke()
            } else {
                onError(RawPhotoFailed("The camera didn't deliver the RAW + JPEG photo"))
            }
        }

        val surfaces = listOfNotNull(warmup, jpegReader.surface, rawReader?.surface)
        createSession(camera, surfaces, displayP3 = p3, onConfigured = { session ->
            warmUp(camera, session, warmup) { _ ->
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegReader.surface)
                        rawReader?.let { addTarget(it.surface) }
                        applyCommon(this)
                        applyPhotoStabilization(this, chars)
                        set(CaptureRequest.JPEG_ORIENTATION, outputRotation(chars))
                        set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                        location?.let { set(CaptureRequest.JPEG_GPS_LOCATION, it) }
                        // Keep the focus/exposure warm-up locked on the tapped spot.
                        tap?.let { applyTapMetering(this, chars, it) }
                        // Long-press lock: same lens position as the warm-up (manual focus still wins).
                        lockedFocus(chars)?.let { applyLockedFocus(this, it) }
                        applyProConfig(this)
                    }.build()
                    session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) = onTaken()

                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                            rawResult = result
                            maybeFinish()
                        }

                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                            cleanup()
                            val message = "Capture failed: ${failure.reason}"
                            // Not when the session was closed on purpose (REASON_FLUSHED).
                            val rawFailed = rawReader != null && failure.reason == CaptureFailure.REASON_ERROR
                            onError(if (rawFailed) RawPhotoFailed(message) else Exception(message))
                        }
                    }, backgroundHandler)
                    rawDeadline?.let {
                        val shutterNs = currentProConfig.shutterSpeedNs.takeIf { isProMode }
                        backgroundHandler?.postDelayed(it, RawFallback.waitMs(shutterNs))
                    }
                } catch (e: Exception) {
                    cleanup()
                    onError(e)
                }
            }
        }, onFailed = {
            cleanup()
            val message = "Session configuration failed"
            onError(if (rawReader != null) RawPhotoFailed(message) else Exception(message))
        })
    }

    /**
     * Saves the camera's JPEG as is when it already matches the viewfinder, otherwise decodes
     * only the visible region, turns it upright (the camera may have rotated the pixels or
     * only tagged EXIF), mirrors front selfies if wanted and re-encodes it.
     */
    private fun finishJpeg(bytes: ByteArray, size: Size, chars: CameraCharacteristics, location: Location?): Uri? {
        val extra = extraCrop()
        val view = photoAspect()?.let { FrameGeometry.centerCrop(size.width, size.height, it) }
        // Zoom past the camera's maximum (ExtendedZoom): decode only that crop, scaled back below.
        val box = if (extra > 1f) ExtendedZoom.cropBox(view ?: FrameGeometry.Box(0, 0, size.width, size.height), extra) else view
        val crop = box != null && (box.width != size.width || box.height != size.height)
        val mirror = currentPrefs.mirrorSelfies && isFront(chars)
        if (!crop && !mirror) return saveJpegBytes(bytes)
        val orientation = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        val region = box?.let { Rect(it.left, it.top, it.left + it.width, it.top + it.height) }
            ?: Rect(0, 0, size.width, size.height)
        // A centered crop of the stored image is the same centered crop after rotating it.
        val decoded = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            .run { try { decodeRegion(region, null) } finally { recycle() } }
            ?.let { ImageTags.normalizeDecoded(it) }
            ?: return null
        val full = if (box != null && extra > 1f) {
            val target = view ?: FrameGeometry.Box(0, 0, size.width, size.height)
            Bitmap.createScaledBitmap(decoded, target.width, target.height, true).also { if (it !== decoded) decoded.recycle() }
        } else decoded
        val upright = rotate(full, degrees)
        val finished = if (mirror) {
            Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply { postScale(-1f, 1f) }, true)
                .also { if (it !== upright) upright.recycle() }
        } else upright
        return mediaSaver.saveJpeg(finished, MediaKind.PHOTO, "IMG", location).also { finished.recycle() }
    }

    private fun saveJpegBytes(bytes: ByteArray): Uri? =
        mediaSaver.saveImage(MediaKind.PHOTO, mediaSaver.newPhotoValues("IMG")) { uri ->
            mediaSaver.output(uri) { it.write(bytes) }
        }

    private fun saveDng(chars: CameraCharacteristics, image: Image, result: TotalCaptureResult, rotation: Int, location: Location?) {
        val values = mediaSaver.newPhotoValues("RAW").apply {
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
        }
        try {
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(
                    when (rotation) {
                        90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
                        180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
                        270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
                        else -> android.media.ExifInterface.ORIENTATION_NORMAL
                    }
                )
                location?.let { dng.setLocation(it) }
                mediaSaver.saveImage(MediaKind.PHOTO, values) { uri -> mediaSaver.output(uri) { dng.writeImage(it, image) } }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save DNG", e)
        } finally {
            image.close()
        }
    }

    private fun decodeJpeg(image: Image): Bitmap? {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        })?.let { ImageTags.normalizeDecoded(it) }
    }

    /** A camera JPEG's bytes, or null when there isn't even room for those. */
    private fun jpegBytes(image: Image): ByteArray? = try {
        val buffer = image.planes[0].buffer.duplicate().apply { rewind() }
        ByteArray(buffer.remaining()).also { buffer.get(it) }
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    /** Manual controls, only while the panel is on (same rules as CameraXProvider.applyProConfigLive). */
    private fun applyProConfig(builder: CaptureRequest.Builder) {
        if (!isProMode) return
        val cfg = currentProConfig
        if (cfg.hasManualExposure) {
            // Manual exposure needs both values; fill the missing one like the preview does.
            builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_OFF
            builder[CaptureRequest.SENSOR_SENSITIVITY] = cfg.iso ?: ProConfig.MANUAL_DEFAULT_ISO
            builder[CaptureRequest.SENSOR_EXPOSURE_TIME] = cfg.shutterSpeedNs ?: ProConfig.MANUAL_DEFAULT_SHUTTER_NS
        }
        cfg.focusDistance?.let {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
            builder[CaptureRequest.LENS_FOCUS_DISTANCE] = it
        }
        cfg.whiteBalanceKelvin?.let { kelvin ->
            builder[CaptureRequest.CONTROL_AWB_MODE] = when {
                kelvin < 3300 -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                kelvin < 4600 -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                kelvin < 6000 -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                else -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            }
        }
    }

    // ---------------------------------------------------------------------
    // Slow motion
    // ---------------------------------------------------------------------

    override fun startSlowMoVideo(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        startBackgroundThread()
        val handler = backgroundHandler ?: run {
            onError(IllegalStateException("Camera thread not running"))
            return
        }
        val timeLapse = currentMode == CameraMode.TIME_LAPSE
        // Plain video reaches Camera2 only for a lens CameraX can't record from (no profiles).
        val lensVideo = currentMode == CameraMode.VIDEO
        handler.post {
            val token = ++recordingToken
            val cameraId = if (timeLapse || lensVideo) findCameraId(currentCameraSelector) else findHighSpeedCamera()
            if (cameraId == null) {
                onError(
                    CaptureProblemException(
                        when {
                            timeLapse -> CaptureProblem.NO_CAMERA
                            isFrontCamera -> CaptureProblem.SLOW_MOTION_FRONT
                            else -> CaptureProblem.SLOW_MOTION_UNSUPPORTED
                        }
                    )
                )
                return@post
            }
            openCamera(cameraId, { camera ->
                when {
                    token != recordingToken -> {
                        // Stopped while the camera was opening: nothing was recorded.
                        camera.close()
                        if (cameraDevice == camera) cameraDevice = null
                    }
                    timeLapse -> setupTimeLapseRecording(camera, token, onSuccess, onError)
                    lensVideo -> setupLensVideoRecording(camera, token, onSuccess, onError)
                    else -> setupHighSpeedRecording(camera, token, onSuccess, onError)
                }
            }, { e ->
                if (token == recordingToken) {
                    abortSlowMo()
                    onError(e)
                }
            })
        }
    }

    /**
     * MediaRecorder writing [size] video at 30 fps (silent unless [withAudio]) into a new pending
     * MediaStore video, as H.264 at [h264BitRate] or, when Video format is HEVC or AV1 and the encoder
     * hardware handles [size] at [operatingFps] (frames the encoder takes per second), as that at a
     * lower rate (VideoEncodingPolicy). MediaRecorder's MP4 files don't take Opus: the sound
     * is always AAC. Audio zoom applies to recordings with sound.
     */
    @android.annotation.SuppressLint("InlinedApi") // AV1: VideoEncoders.supports is false before Android 14
    private fun prepareRecorder(
        kind: MediaKind,
        prefix: String,
        chars: CameraCharacteristics,
        size: Size,
        h264BitRate: Int,
        operatingFps: Int,
        withAudio: Boolean = false,
        configure: MediaRecorder.() -> Unit = {},
    ): MediaRecorder {
        val codec = VideoEncodingPolicy.codecFor(currentPrefs.videoCodec) {
            VideoEncoders.supports(it, size.width, size.height, operatingFps)
        }
        Log.i(TAG, "$prefix video format: ${codec.reason}, ${size.width}x${size.height} at $operatingFps fps" +
            if (currentPrefs.hdrVideo) " (HDR video is CameraX Video only: SDR)" else "")
        val video = mediaSaver.openVideo(kind, prefix) ?: throw CaptureProblemException(CaptureProblem.VIDEO_NOT_CREATED)
        slowMoUri = video.uri // a failure below deletes the entry (abortSlowMo)
        val pfd = video.file
        slowMoPfd = pfd
        val mic = externalMics.use(currentPrefs)
        if (withAudio) externalMics.begin(mic)
        return MediaRecorder(context).apply {
            mediaRecorder = this
            // Sources come before the output format, encoders after it.
            if (withAudio) setAudioSource(externalMics.sourceFor(currentPrefs))
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(
                when (codec.codec) {
                    VideoCodec.HEVC -> MediaRecorder.VideoEncoder.HEVC
                    VideoCodec.AV1 -> MediaRecorder.VideoEncoder.AV1
                    VideoCodec.H264 -> MediaRecorder.VideoEncoder.H264
                }
            )
            if (withAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(LENS_VIDEO_AUDIO_BIT_RATE)
                setAudioSamplingRate(LENS_VIDEO_AUDIO_SAMPLE_RATE)
                setAudioChannels(2)
            }
            setVideoFrameRate(SlowMotion.PLAYBACK_FPS)
            setVideoSize(size.width, size.height)
            setVideoEncodingBitRate(VideoEncodingPolicy.bitRate(h264BitRate, codec.codec))
            setOrientationHint(outputRotation(chars))
            locationProvider()?.let { setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
            configure()
            if (video.sizeLimit > 0) setMaxFileSize(video.sizeLimit)
            setOutputFile(pfd.fileDescriptor)
            prepare()
            // Steers the phone's own microphones only.
            if (withAudio && currentPrefs.audioZoom && mic == MicUse.PHONE) applyAudioZoom(this, chars)
        }
    }

    /**
     * Audio zoom on a MediaRecorder recording: narrows (or, on the ultrawide, widens) the
     * microphones' pickup to the recording's zoom relative to the main camera
     * (VideoEncodingPolicy.microphoneFieldDimension). The zoom is fixed for Camera2 recordings,
     * so this is set once. Whether the phone's microphones honor it is up to the audio HAL.
     */
    private fun applyAudioZoom(recorder: MediaRecorder, chars: CameraCharacteristics) {
        val front = chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        // A lens outside the default camera (e.g. a 5x telephoto) counts from the main camera's 1x.
        val lensScale = LensSelectors.labelScaleOf(currentCameraSelector) ?: 1f
        val zoom = currentZoomRatio * lensScale
        val dimension = VideoEncodingPolicy.microphoneFieldDimension(zoom, front)
        val accepted = try {
            recorder.setPreferredMicrophoneFieldDimension(dimension)
        } catch (e: Exception) {
            Log.w(TAG, "Audio zoom rejected", e)
            false
        }
        Log.i(TAG, "Audio zoom: ${zoom}x -> microphone field dimension $dimension, " +
            if (accepted) "accepted" else "not supported here")
    }

    /**
     * Surface over the UI's recording preview with buffers of the stream [size], or null when
     * the UI shows none. Reports the upright size first so the view can crop it.
     */
    private fun attachRecordingPreview(size: Size, chars: CameraCharacteristics): Surface? {
        val target = recordingPreview ?: return null
        return try {
            target.surfaceTexture.setDefaultBufferSize(size.width, size.height)
            val sideways = (chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90) % 180 != 0
            target.onStreamSize(if (sideways) Size(size.height, size.width) else size)
            Surface(target.surfaceTexture).also { recordingPreviewSurface = it }
        } catch (e: Exception) {
            Log.w(TAG, "Recording preview unavailable", e)
            null
        }
    }

    private fun releaseRecordingPreviewSurface() {
        recordingPreviewSurface?.release()
        recordingPreviewSurface = null
    }

    /**
     * Creates the recording session with the live [preview] as a second output when there is
     * one (if the camera rejects that, records without it), runs [repeat] to start the frames,
     * then starts [recorder]. Callbacks of a stopped recording ([token] outdated) do nothing.
     */
    private fun startRecordingSession(
        camera: CameraDevice,
        token: Int,
        recorder: MediaRecorder,
        recorderSurface: Surface,
        preview: Surface?,
        type: Int,
        label: String,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit,
        repeat: (CameraCaptureSession, List<Surface>) -> Unit,
    ) {
        val targets = listOfNotNull(preview, recorderSurface)
        recorder.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                backgroundHandler?.post {
                    // Stopped by hand in the same moment: that has reported it.
                    if (token == recordingToken) finishRecording({ onError(CaptureProblemException(CaptureProblem.VIDEO_SIZE_LIMIT)) }, onError)
                }
            }
        }
        fun fallBack(cause: Exception?) {
            if (preview != null) {
                Log.w(TAG, "$label session with live preview failed; recording without it", cause)
                releaseRecordingPreviewSurface()
                startRecordingSession(camera, token, recorder, recorderSurface, null, type, label, onSuccess, onError, repeat)
            } else {
                abortSlowMo()
                onError(cause ?: Exception("$label session configuration failed"))
            }
        }
        try {
            createSession(camera, targets, type, onConfigured = { session ->
                if (token != recordingToken) return@createSession
                try {
                    repeat(session, targets)
                    recorder.start()
                    onSuccess()
                } catch (e: Exception) {
                    abortSlowMo()
                    onError(e)
                }
            }, onFailed = {
                if (token == recordingToken) fallBack(null)
            })
        } catch (e: Exception) {
            fallBack(e)
        }
    }

    /** Every photo taken here, and the metering before it: optical only, like the viewfinder's (VideoStabilizationPolicy.forPhoto). */
    private fun applyPhotoStabilization(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val choice = VideoStabilizationPolicy.forPhoto(chars[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION])
        builder[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = choice.videoMode
        choice.opticalMode?.let { builder[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE] = it }
    }

    /** Stabilization for a Camera2 recording, as set and as the camera supports it (VideoStabilizationPolicy). */
    private fun applyVideoStabilization(builder: CaptureRequest.Builder, chars: CameraCharacteristics, what: String, forZoom: Boolean = false) {
        val electronic = chars[CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]
        val optical = chars[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
        val zoom = currentZoomRatio * (LensSelectors.labelScaleOf(currentCameraSelector) ?: 1f)
        val chosen = currentPrefs.videoStabilization
        val setting = if (!forZoom) chosen else {
            VideoStabilizationPolicy.forZoom(chosen, zoom, false, electronic, guaranteedSize = true)
        }
        val choice = VideoStabilizationPolicy.choose(setting, electronic, optical, android.os.Build.VERSION.SDK_INT)
        val why = if (setting != chosen) " (set to Standard, Strong for a zoom of ${zoom}x)" else ""
        Log.i(TAG, "$what: " + VideoStabilizationPolicy.describe(setting.name, electronic, optical, choice) + why)
        builder[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = choice.videoMode
        choice.opticalMode?.let { builder[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE] = it }
    }

    /**
     * Time lapse: a regular repeating session feeds MediaRecorder, which keeps one
     * frame every 1/[TIME_LAPSE_CAPTURE_FPS] s and encodes at 30 fps (15x speed-up).
     */
    private fun setupTimeLapseRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val configs = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            val size = configs?.getOutputSizes(MediaRecorder::class.java)
                ?.filter { it.width <= 1920 && it.height <= 1080 && it.width * 9 == it.height * 16 }
                ?.maxByOrNull { it.width * it.height }
                ?: Size(1280, 720)
            val fpsRange = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                ?.filter { it.upper == 30 }?.minByOrNull { it.lower } ?: Range(15, 30)

            // The encoder gets 30 frames per second of output.
            val recorder = prepareRecorder(MediaKind.TIME_LAPSE, "TIMELAPSE", chars, size, 12_000_000, SlowMotion.PLAYBACK_FPS) {
                setCaptureRate(TIME_LAPSE_CAPTURE_FPS)
            }
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_REGULAR,
                "Time-lapse", onSuccess, onError,
            ) { session, targets ->
                // The preview runs at 30 fps; MediaRecorder keeps 2 frames a second.
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    applyCommon(this)
                    applyTorch(this, chars)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    applyVideoStabilization(this, chars, "Time-lapse")
                }.build()
                session.setRepeatingRequest(request, null, backgroundHandler)
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /**
     * Ordinary video from a lens CameraX has no recorder profiles for (issue #19; adapted from
     * @theogatsios's fork, commit 71d78c2b): H.264 with sound when allowed, at the chosen
     * resolution (4K or 1080p, 16:9, or the largest 16:9 size below it the lens offers), 60 fps
     * when set and the lens can run it at that size, else a steady 30 fps (LensVideo.choose),
     * stabilization as set. The zoom is fixed for the recording.
     */
    private fun setupLensVideoRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val maxWidth = if (currentPrefs.videoResolution == com.fearmikey.camera.domain.model.VideoResolution.RES_4K) {
                LensVideo.UHD_WIDTH
            } else {
                LensVideo.FHD_WIDTH
            }
            val configMap = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            val streams = configMap?.getOutputSizes(MediaRecorder::class.java).orEmpty().map {
                LensVideoStream(it.width, it.height, configMap?.getOutputMinFrameDuration(MediaRecorder::class.java, it) ?: 0L)
            }
            val aeRanges = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
                .map { it.lower..it.upper }
            val video = LensVideo.choose(currentPrefs.videoFrameRate, maxWidth, streams, aeRanges)
            val size = Size(video.width, video.height)
            val fpsRange = Range(video.fpsRange.first, video.fpsRange.last)
            val withAudio = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            Log.i(
                TAG,
                "Lens video on ${camera.id}: ${size.width}x${size.height} at $fpsRange, encoder ${video.encoderFps} fps, " +
                    "${video.bitRate / 1_000_000} Mbps (wanted ${currentPrefs.videoFrameRate.name}), audio $withAudio",
            )
            video.note?.let { Log.i(TAG, "Lens video: $it") }

            val recorder = prepareRecorder(MediaKind.VIDEO, "VID", chars, size, video.bitRate, video.encoderFps, withAudio) {
                setVideoFrameRate(video.encoderFps) // overrides prepareRecorder's 30 fps default
            }
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_REGULAR,
                "Lens video", onSuccess, onError,
            ) { session, targets ->
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    applyCommon(this)
                    applyTorch(this, chars)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    // The session is new and the zoom fixed: Strong for far zoom needs no switch here.
                    applyVideoStabilization(
                        this, chars, "Lens video",
                        forZoom = size.width <= LensVideo.FHD_WIDTH && video.encoderFps <= 30,
                    )
                }.build()
                session.setRepeatingRequest(request, null, backgroundHandler)
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /**
     * Slow motion: a constrained high-speed session at the chosen rate (UserPreferences.slowMotionFps,
     * else the closest the camera offers) feeds MediaRecorder, which encodes at 30 fps so the file
     * itself plays back slowed down. The live preview gets the first frame of every burst.
     */
    private fun setupHighSpeedRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val configs = highSpeedConfigs(camera.id, chars)
            val fps = SlowMotion.resolveFps(currentPrefs.slowMotionFps, SlowMotion.rates(configs))
            val config = fps?.let { SlowMotion.pick(configs, it) }
                ?: throw CaptureProblemException(CaptureProblem.SLOW_MOTION_UNSUPPORTED)
            val fpsRange = Range(config.fps, config.fps)
            val size = Size(config.width, config.height)
            Log.i(TAG, "Slow motion: ${size.width}x${size.height} at ${config.fps} fps")

            val recorder = prepareRecorder(MediaKind.SLOW_MOTION, "SLOMO", chars, size, SlowMotion.bitRate(config), config.fps) {
                setCaptureRate(config.fps.toDouble())
            }
            // Every output of a high-speed session must have the recording's size.
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_HIGH_SPEED,
                "High-speed", onSuccess, onError,
            ) { session, targets ->
                val highSpeed = session as CameraConstrainedHighSpeedCaptureSession
                fun request(withControls: Boolean) = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    if (withControls) {
                        // Zoom, brightness and torch are among the keys high-speed sessions accept.
                        applyCommon(this)
                        applyTorch(this, chars)
                    }
                }.build()
                // In each burst only the first request also targets the preview (30 fps there).
                try {
                    highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request(true)), null, backgroundHandler)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "High-speed request rejected with zoom/torch; recording without them", e)
                    highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request(false)), null, backgroundHandler)
                }
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /** Background thread. Drops a recording that failed to start: deletes the file, closes the camera. */
    private fun abortSlowMo() {
        recordingToken++
        closeCamera() // before the recorder, see finishRecording
        mediaRecorder?.release()
        mediaRecorder = null
        externalMics.end()
        slowMoPfd?.close()
        slowMoPfd = null
        slowMoUri?.let { deleteEntry(it) }
        slowMoUri = null
        releaseRecordingPreviewSurface()
    }

    override fun stopSlowMoVideo(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val handler = backgroundHandler ?: run {
            onError(IllegalStateException("Not recording"))
            return
        }
        // Off the main thread: finalizing the MP4 in MediaRecorder.stop can take a while.
        handler.post { finishRecording(onSuccess, onError) }
    }

    /** Background thread. Saves the recording and closes the camera; exactly one callback. */
    private fun finishRecording(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val start = android.os.SystemClock.elapsedRealtime()
        recordingToken++ // a start that is still opening the camera backs out
        val uri = slowMoUri
        var ok = mediaRecorder != null
        // The camera first: closing it waits until it has let go of its frames. Stopping the recorder
        // takes the surface away from a camera still sending 120 or 240 frames a second; on a Pixel 10
        // Pro XL its driver then hung and crashed, and the viewfinder stood still for seconds.
        closeCamera()
        val closed = android.os.SystemClock.elapsedRealtime()
        try {
            mediaRecorder?.stop()
        } catch (e: RuntimeException) {
            // Thrown when no frames were recorded (or the recorder never started).
            Log.w(TAG, "MediaRecorder.stop failed", e)
            ok = false
        }
        mediaRecorder?.release()
        mediaRecorder = null
        externalMics.end()
        slowMoPfd?.close()
        slowMoPfd = null
        slowMoUri = null
        releaseRecordingPreviewSurface()
        Log.i(TAG, "Recording stopped: camera closed in ${closed - start} ms, file finished in ${android.os.SystemClock.elapsedRealtime() - closed} ms")

        when {
            // Stopped before the camera was even open.
            uri == null -> onError(CaptureProblemException(CaptureProblem.VIDEO_TOO_SHORT))
            ok -> {
                // 0 rows or an exception: the entry went with the SD card it was on.
                val published = runCatching {
                    context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                }.onFailure { Log.w(TAG, "Recording not published", it) }.getOrDefault(0)
                if (published > 0) onSuccess(uri.toString()) else onError(CaptureProblemException(CaptureProblem.VIDEO_NOT_SAVED))
            }
            else -> {
                deleteEntry(uri)
                onError(CaptureProblemException(CaptureProblem.VIDEO_TOO_SHORT))
            }
        }
    }

    /** MediaStore throws for an entry on an SD card that was taken out. */
    private fun deleteEntry(uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }.onFailure { Log.w(TAG, "Entry not deleted: $uri", it) }
    }

    override fun setRecordingPreview(target: RecordingPreviewTarget?) {
        recordingPreview = target
    }

    /**
     * Cached per facing: the lookup reads the characteristics of every camera (a binder call
     * each) and the answer never changes, while this is asked after every rebind.
     */
    override fun getSlowMotionFrameRates(): List<Int> {
        val key = if (isFrontCamera) "front" else LensSelectors.idOf(currentCameraSelector) ?: "back"
        return slowMotionRatesCache.getOrPut(key) {
            val id = findHighSpeedCamera() ?: return@getOrPut emptyList()
            SlowMotion.rates(highSpeedConfigs(id, cameraManager.getCameraCharacteristics(id)))
        }
    }

    /** Fixed-rate high-speed sizes of a camera (recording needs a fixed rate). */
    private fun highSpeedConfigs(cameraId: String, chars: CameraCharacteristics): List<HighSpeedConfig> =
        highSpeedConfigCache.getOrPut(cameraId) {
            val hasHighSpeed = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
            val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            if (!hasHighSpeed || map == null) return@getOrPut emptyList()
            runCatching {
                map.highSpeedVideoSizes.flatMap { size ->
                    map.getHighSpeedVideoFpsRangesFor(size)
                        .filter { it.lower == it.upper }
                        .map { HighSpeedConfig(size.width, size.height, it.upper) }
                }
            }.getOrElse {
                Log.w(TAG, "High-speed configurations unreadable for camera $cameraId", it)
                emptyList()
            }
        }

    /** Video "Flash On" (or Torch carried over from Photo) is a torch; CameraX is unbound while Camera2 records, so set it here. */
    private fun applyTorch(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val wanted = currentPrefs.videoLightOn && !isFrontCamera &&
            chars[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
        if (!wanted) return
        builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_ON
        builder[CaptureRequest.FLASH_MODE] = CaptureRequest.FLASH_MODE_TORCH
    }

    override fun pauseVideo() {
        backgroundHandler?.post {
            try {
                mediaRecorder?.pause()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Pause before the recording started", e)
            }
        }
    }

    override fun resumeVideo() {
        backgroundHandler?.post {
            try {
                mediaRecorder?.resume()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Resume without a paused recording", e)
            }
        }
    }

    /** Scanned once: the answer never changes while the app runs. */
    private val rearLensScan: List<com.fearmikey.camera.domain.model.RearLens> by lazy {
        findMainCameraId(CameraSelector.DEFAULT_BACK_CAMERA)?.let { LensCatalog.extraLenses(cameraManager, it) }.orEmpty()
    }

    override fun getRearLenses(): List<com.fearmikey.camera.domain.model.RearLens> = rearLensScan

    // CameraXProvider decides this (HybridCaptureEngine asks it); Camera2 records whatever it is given.
    override val videoNeedsCamera2: Boolean get() = false

    override fun captureVideoSnapshot(onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit) {
        onError(UnsupportedOperationException("Video snapshot not supported during slow motion"))
    }

    // ---------------------------------------------------------------------
    // Astro
    // ---------------------------------------------------------------------

    /** Session in progress; set on the main thread (start) and cleared from [AstroCapture]'s thread. */
    @Volatile private var astro: AstroCapture? = null

    override fun getAstroCapabilities(): com.fearmikey.camera.domain.model.AstroCapabilities? {
        val cameraId = findCameraId(currentCameraSelector) ?: return null
        return AstroCapture.capabilities(cameraManager.getCameraCharacteristics(cameraId))
    }

    /** [onEvent] is called on the Camera2 background thread (HybridCaptureEngine moves it to main). */
    override fun startAstro(
        config: com.fearmikey.camera.domain.model.AstroConfig,
        onEvent: (com.fearmikey.camera.domain.model.AstroEvent) -> Unit,
    ) {
        if (astro != null) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, IllegalStateException("An Astro session is already running")))
            return
        }
        startBackgroundThread()
        val handler = backgroundHandler
        val cameraId = findCameraId(currentCameraSelector)
        if (handler == null || cameraId == null) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, CaptureProblemException(CaptureProblem.NO_CAMERA)))
            return
        }
        val session = try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            AstroCapture(
                context = context,
                mediaSaver = mediaSaver,
                cameraManager = cameraManager,
                handler = handler,
                cameraId = cameraId,
                config = config,
                zoomRatio = currentZoomRatio,
                rotation = outputRotation(chars),
                location = locationProvider(),
                onEvent = { event ->
                    if (event is com.fearmikey.camera.domain.model.AstroEvent.Finished) astro = null
                    onEvent(event)
                },
            )
        } catch (e: Exception) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, e))
            return
        }
        astro = session
        // Any device left open by an earlier capture goes first (on its thread), then Astro opens.
        handler.post { closeCamera() }
        session.start()
    }

    override fun stopAstro() {
        astro?.stop()
    }

    private fun findCameraId(selector: CameraSelector): String? {
        // A rear lens outside the default camera, chosen in the lens row (LensSelectors).
        LensSelectors.idOf(selector)?.let { return it }
        return findMainCameraId(selector)
    }

    /** The default camera facing [selector]'s way (CameraX's DEFAULT_*_CAMERA), whatever lens is chosen. */
    private fun findMainCameraId(selector: CameraSelector): String? {
        val lensFacing = if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return cameraManager.cameraIdList.firstOrNull {
            cameraManager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == lensFacing
        }
    }

    /**
     * A high-speed capable camera facing the same way as the selected one (never silently the
     * other side: selfie slow motion must not record from the rear camera).
     */
    private fun findHighSpeedCamera(): String? {
        val lensFacing = if (isFrontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val preferred = findCameraId(currentCameraSelector)
        val candidates = listOfNotNull(preferred) + cameraManager.cameraIdList.filter { it != preferred }
        return candidates.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars[CameraCharacteristics.LENS_FACING] == lensFacing &&
                SlowMotion.rates(highSpeedConfigs(id, chars)).isNotEmpty()
        }
    }

    // ---------------------------------------------------------------------
    // State setters (CameraX owns live preview controls)
    // ---------------------------------------------------------------------

    override fun setProMode(enabled: Boolean) {
        isProMode = enabled
    }

    override fun updateManualConfig(config: ProConfig) {
        currentProConfig = config
    }

    override fun setZoom(ratio: Float) {
        // Applied to Camera2 bursts so Night/HDR respect the selected zoom.
        currentZoomRatio = ratio
    }

    /** CONTROL_ZOOM_RATIO_RANGE's upper end per camera id (read once; 0 = unknown). */
    private val maxZoomCache = java.util.concurrent.ConcurrentHashMap<String, Float>()

    /** The current camera's own maximum zoom, or 0 while unknown. */
    private fun maxHardwareZoom(): Float {
        val id = findCameraId(currentCameraSelector) ?: return 0f
        return maxZoomCache.getOrPut(id) {
            runCatching { cameraManager.getCameraCharacteristics(id)[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]?.upper }
                .getOrNull() ?: 0f
        }
    }

    /** Center crop on top of the camera's zoom for zoom past its maximum (ExtendedZoom; 1 = none). */
    private fun extraCrop(): Float =
        shotZoom?.let { currentZoomRatio / it } ?: ExtendedZoom.extraCrop(currentZoomRatio, maxHardwareZoom())

    /** Remembers the tap; the next capture meters and focuses there (CameraX reports focus). */
    override fun focusAt(x: Float, y: Float, lock: Boolean, light: Boolean, onComplete: (Boolean) -> Unit) {
        focusPoint = x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
        lockedFocusDistance = null
    }

    /**
     * Lens position (diopters) of the viewfinder's long-press lock, or null without one. Set by
     * HybridCaptureEngine right before a capture: CameraX measured it, and with the picture
     * recomposed since, focusing on the tapped spot again would hit something else.
     */
    fun setLockedFocusDistance(distance: Float?) {
        lockedFocusDistance = distance
    }

    /** Where the viewfinder was in focus last: used by Night when its own autofocus finds nothing (NightFocus). */
    fun setViewfinderFocus(focus: NightFocus.Reading?) {
        viewfinderFocus = focus
    }

    override fun cancelFocus() {
        focusPoint = null
        lockedFocusDistance = null
    }

    override fun setOnFocusReleasedListener(listener: () -> Unit) {}

    override fun setViewfinderAspectRatio(widthOverHeight: Float) {
        if (widthOverHeight > 0f) viewfinderWOverH = widthOverHeight
    }
    override fun setFlashMode(flashMode: FlashMode) {}
    override fun setTorchEnabled(enabled: Boolean) {}
    /** Only CameraX focuses with the light. */
    override fun endFocusLight(then: (Boolean) -> Unit) = then(true)
    override fun cancelFocusLight() {}
    override fun playShutterSound() {}
    override fun playTimerTickSound() {}
    override fun playStartRecordingSound() {}
    override fun playStopRecordingSound() {}
    override fun setGestureTriggerEnabled(enabled: Boolean) {}
    override fun setOnGestureListener(listener: (GestureResult) -> Unit) {}
    override fun setOnPanoramaProgressListener(listener: (com.fearmikey.camera.domain.model.PanoramaProgress) -> Unit) {}
    override fun setOnCameraReadyListener(listener: () -> Unit) {}

    override fun setTargetRotation(rotation: Int) {
        targetRotation = rotation
    }

    override fun setExposureCompensation(index: Int) {
        exposureIndex = index
    }

    // Scene analysis runs on the CameraX preview, not here.
    override fun setOnLowLightListener(listener: (Boolean) -> Unit) {}

    /** Called on the Camera2 background thread (HybridCaptureEngine moves it to the main thread). */
    override fun setOnCaptureProgressListener(listener: (Float) -> Unit) {
        progressListener = listener
    }

    /** Called on the Camera2 background thread, like the progress listener. Stacks only. */
    override fun setOnCaptureStageListener(listener: (CaptureStage) -> Unit) {
        stageListener = listener
    }

    /** Called on the Camera2 background thread, like the progress listener. Night only. */
    override fun setOnNightPreviewListener(isShown: () -> Boolean, listener: (android.graphics.Bitmap) -> Unit) {
        nightPreviewShown = isShown
        nightPreviewListener = listener
    }

    override fun finishCaptureEarly() {
        val stop = stackStopper ?: return
        backgroundHandler?.post(stop)
    }
    override fun setOnCodeScanListener(listener: (com.fearmikey.camera.data.engine.analysis.CodeScanFrame) -> Unit) = Unit
    override fun setOnPortraitFacesListener(listener: (com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame) -> Unit) = Unit
    override fun setOnSensorFacesListener(listener: (com.fearmikey.camera.data.engine.analysis.SensorFaces) -> Unit) = Unit

    // Camera2 captures (Night, HDR, RAW, ...) hold the camera until they are saved.
    override fun setOnCaptureHandedOffListener(listener: () -> Unit) = Unit
    /** Bursts are routed by HybridCaptureEngine (it calls [captureZoomBurst]). */
    override fun plansZoomBurst(): Boolean = false

    override fun startBurst(onTaken: (Int) -> Unit, onEnd: (lastUri: String?, saved: Int, failed: Int) -> Unit) = onEnd(null, 0, 0) // CameraX only

    override fun stopBurst() = Unit

    override fun startPanorama(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Panorama not supported in Camera2Provider"))
    }

    override fun stopPanorama(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Panorama not supported in Camera2Provider"))
    }

    override fun unbind() {
        // The camera thread quits below: an Astro session can't report any more.
        astro?.let { session ->
            astro = null
            backgroundHandler?.post { session.abandon() } ?: session.abandon()
        }
        // Recording state belongs to the background thread; quitSafely still runs this.
        val handler = backgroundHandler
        if (handler != null) {
            handler.post { if (mediaRecorder != null) abortSlowMo() else closeCamera() }
        } else {
            closeCamera()
        }
        stopBackgroundThread()
    }

    private companion object {
        const val TAG = "Camera2Provider"
        // Night's exposure and frame count rules are in domain/model/NightExposure.kt.
        const val NIGHT_PROBE_ROUNDS = 2 // test frames before the burst, at most
        /** Night's own metering, where the viewfinder's can't be used, comes out of the burst's time. */
        const val NIGHT_METER_MS = 600L
        const val NIGHT_TAP_EXTRA_MS = 300L
        const val SENSOR_READOUT_MS = 30L // from the end of the first row's exposure to the last row's
        const val TEST_SERIES_MAX_NS = 100_000_000L
        const val PROBE_RESULT_MS = 40L // the longest wait for a test frame's result after its picture
        const val PROBE_BLOCK = 8 // luma histogram: means of 8 x 8 px
        const val STACK_EARLY_STOP_MIN_FRAMES = 3 // finishCaptureEarly still merges at least this many
        const val LONG_EXPOSURE_FRAMES_MIN = 16
        const val LONG_EXPOSURE_FRAMES_MAX = 32
        const val LONG_EXPOSURE_TARGET_NS = 2_000_000_000L // planned burst length (back-to-back frames)
        const val DEFAULT_FRAME_DURATION_NS = 33_333_333L // if the stream's minimum is unknown
        const val TIME_LAPSE_CAPTURE_FPS = 2.0
        const val MAX_NIGHT_PIXELS = 12_600_000L // Night and Long exposure stacks
        const val MAX_HDR_PIXELS = 8_400_000L
        const val TAP_REGION_SIZE = 0.1f // tap metering region, fraction of the frame (as CameraX)
        const val TAP_FOCUS_EXTRA_MS = 1000L // extra warm-up time for an AF scan after a tap
        const val HANDHELD_MAX_EXPOSURE_NS = 125_000_000L // 1/8 s per frame at 1x: hand-holdable
        const val HANDHELD_MAX_EXPOSURE_NO_OIS_NS = 66_000_000L // 1/15 s without optical stabilization
        const val HANDHELD_MIN_EXPOSURE_NS = 33_000_000L // never cap below 1/30 s, even zoomed in
        const val MAX_PLAN_GAIN = 4.0 // Long exposure: brightness the sensor couldn't reach, applied in the merge
        const val HDR_MAX_EXPOSURE_NS = 250_000_000L
        const val LENS_VIDEO_AUDIO_BIT_RATE = 192_000
        const val LENS_VIDEO_AUDIO_SAMPLE_RATE = 48_000
        /** Warm-up ends this long after its limit even if no frame result ever arrives (CamX). */
        const val WARMUP_GRACE_MS = 300L
        const val TEST_SERIES_TIMEOUT_MS = 20_000L
        const val CAPTURE_TIMEOUT_MS = 30_000L // up to 32 full-resolution frames + merge on slow phones
        // Shutter ring progress per stage (multi-frame captures).
        const val PROGRESS_METERED = 0.08f
        const val STACK_PROGRESS_FRAMES_END = 0.85f
        const val HDR_PROGRESS_FRAMES_END = 0.45f
        const val PROGRESS_MERGED = 0.95f
        val HDR_EV_STOPS = listOf(-2f, 0f, 2f)
    }
}
