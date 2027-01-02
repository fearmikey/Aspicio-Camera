package com.fearmikey.camera.data.engine

import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import android.graphics.Bitmap
import com.fearmikey.camera.data.engine.analysis.CodeScanFrame
import com.fearmikey.camera.data.engine.analysis.DocumentFrame
import com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame
import com.fearmikey.camera.data.engine.gesture.GestureResult
import androidx.camera.core.MeteringPoint
import com.fearmikey.camera.domain.model.AstroCapabilities
import com.fearmikey.camera.domain.model.AstroConfig
import com.fearmikey.camera.domain.model.AstroEvent
import com.fearmikey.camera.domain.model.CameraFacings
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CaptureStage
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.FlashMode
import com.fearmikey.camera.domain.model.FocusLight
import com.fearmikey.camera.domain.model.FocusLightSequence
import com.fearmikey.camera.domain.model.PanoramaProgress
import com.fearmikey.camera.domain.model.RearLens

/**
 * Maps a normalized (0..1) viewfinder position to a metering point whose `size` is a fraction
 * of the frame. Returns null while the viewfinder is not laid out yet.
 */
typealias MeteringPointProvider = (x: Float, y: Float, size: Float) -> MeteringPoint?

private val NO_CROP = kotlinx.coroutines.flow.MutableStateFlow(1f)
private val NO_WARNING = kotlinx.coroutines.flow.MutableStateFlow(com.fearmikey.camera.domain.model.SoundWarning.NONE)

interface CaptureEngine {
    fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA,
        meteringPointProvider: MeteringPointProvider = { _, _, _ -> null }
    )
    fun setMode(mode: CameraMode)
    fun applySettings(prefs: UserPreferences)
    /**
     * [onTaken] (main thread): the camera begins to expose the photo, after any focusing and
     * metering with the flash; the moment for the shutter sound. HDR reports its first frame;
     * Night and Long exposure, which expose for seconds, report the start of the capture. May
     * come twice when a failed shot is retaken.
     */
    fun capturePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit = {})

    /**
     * Photo mode: takes one photo after another until [stopBurst] or BurstCapture.MAX_SHOTS. Plain
     * photos as the camera delivers them, without flash, HDR, Night or Zoom Enhance. Main thread:
     * [onTaken] with every photo taken (their number so far), then [onEnd] exactly once, when all
     * are saved: the last one's URI (null when none was), how many were saved and how many failed.
     */
    fun startBurst(onTaken: (Int) -> Unit, onEnd: (lastUri: String?, saved: Int, failed: Int) -> Unit)

    /** Takes no more photos; those already taken are still saved. Does nothing without a burst. */
    fun stopBurst()
    fun startPanorama(onSuccess: () -> Unit, onError: (Exception) -> Unit)
    fun stopPanorama(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)
    fun startSlowMoVideo(onSuccess: () -> Unit, onError: (Exception) -> Unit)
    /** Stops the recording; exactly one of [onSuccess] (saved URI) or [onError] is called. */
    fun stopSlowMoVideo(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)

    /**
     * Live view for Camera2 recordings (Slow motion, Time lapse), or null when the UI has none.
     * Picked up when the next recording starts. CameraX ignores it (its PreviewView keeps working).
     */
    fun setRecordingPreview(target: RecordingPreviewTarget?)

    /**
     * Slow-motion capture rates (fps, ascending) of the selected camera's facing; empty when it
     * has no constrained high-speed video. The recording uses SlowMotion.resolveFps of
     * UserPreferences.slowMotionFps against this list.
     */
    fun getSlowMotionFrameRates(): List<Int>
    /** Viewfinder frames the camera has delivered since the app started; stands still when it is frozen ([com.fearmikey.camera.domain.model.FreezeWatch]). */
    fun deliveredFrames(): Long = 0L

    /**
     * How much closer the video being set up is than the camera's picture (1 = the same): the app's own
     * stabilizer needs room around it. The viewfinder is scaled by it, so it shows what is recorded.
     */
    val recordingCrop: kotlinx.coroutines.flow.StateFlow<Float> get() = NO_CROP

    /**
     * Where to put a viewfinder frame so it shakes less, while the app's own stabilizer records (the phone's
     * steadies the viewfinder itself). [nanos] stamps the frame, or with [next] the one before it. The rooms
     * and [out] are shares of the picture's long side. False: leave it in the middle. Main thread.
     */
    fun steadyViewfinder(
        nanos: Long, next: Boolean, roomRight: Double, roomDown: Double,
        out: com.fearmikey.camera.domain.stabilizer.ViewfinderSteadier.Shift,
    ): Boolean = false

    /** The viewfinder stream is 16:9 for a video mode although another shape is chosen (VideoStreamPolicy.viewfinderShape). */
    val wideVideoViewfinder: kotlinx.coroutines.flow.StateFlow<Boolean>

    /** Whether the running recording's sound is too loud, and why. Camera2 recordings can't tell (always NONE). */
    val soundWarning: kotlinx.coroutines.flow.StateFlow<com.fearmikey.camera.domain.model.SoundWarning> get() = NO_WARNING
    fun pauseVideo()
    fun resumeVideo()
    /** [onTaken]: as in [capturePhoto]. */
    fun captureVideoSnapshot(onSuccess: (String) -> Unit, onError: (Exception) -> Unit, onTaken: () -> Unit = {})
    fun updateManualConfig(config: ProConfig)
    fun getCapabilities(): CameraHardwareCapabilities?

    /**
     * Whether the current camera applies Underwater mode itself (UnderwaterOptions: manual
     * color pipeline + calibration), to viewfinder, photos and video. False = the app's fallback:
     * the viewfinder is tinted, photos are corrected after saving and video stays as shot.
     */
    fun underwaterInCamera(): Boolean
    fun setProMode(enabled: Boolean)
    /** Any thread. */
    fun setZoom(ratio: Float)
    /** A zoom move of a recording begins or ends (its [setZoom] calls come in between): logs what the camera made of it. */
    fun setZoomMoving(moving: Boolean) {}
    /**
     * Focuses and meters at a normalized (0..1) viewfinder position and holds both there until
     * [cancelFocus], another call, or a restart of the camera session
     * ([setOnFocusReleasedListener]).
     *
     * [onComplete] (main thread) reports whether the lens locked on the spot; cameras without
     * autofocus report true. After a failed scan the spot is still metered but the lens goes
     * back to continuous autofocus. A request replaced by a newer one reports nothing.
     *
     * [lock] is the long-press AE/AF lock: once focused, exposure is frozen too as soon as it
     * has settled on the spot, so the picture can be recomposed. Camera2 captures (Night, HDR,
     * RAW) then reuse the locked lens position instead of focusing on the spot again.
     *
     * [light]: the rear light may help while the viewfinder is dark ([FocusLight]). It goes off
     * before [onComplete], and exposure is then measured again without it, with the lens held.
     */
    fun focusAt(x: Float, y: Float, lock: Boolean = false, light: Boolean = false, onComplete: (Boolean) -> Unit = {})

    /**
     * The shutter was pressed: a focus light goes off. [then] (main thread) gets true once exposure
     * is the scene's own again (at once when no light was used, at most
     * [FocusLightSequence.SHUTTER_WAIT_MAX_MS] later), or false when the camera was let go of meanwhile.
     */
    fun endFocusLight(then: (Boolean) -> Unit = {})

    /** Leaving: a focus light goes off at once, and whatever waits in [endFocusLight] gets false. */
    fun cancelFocusLight()

    /** Drops what [focusAt] holds: back to continuous autofocus and normal metering. */
    fun cancelFocus()

    /**
     * Called (main thread) when the engine itself dropped what [focusAt] held because the
     * camera session restarted (a settings rebind, or the camera coming back from a Camera2
     * capture or recording).
     */
    fun setOnFocusReleasedListener(listener: () -> Unit)

    /**
     * Width / height of the visible viewfinder (portrait UI). Photos are cropped to what it
     * shows (the full-screen and square ratios crop the 4:3 stream) and Camera2 maps taps through it.
     */
    fun setViewfinderAspectRatio(widthOverHeight: Float)
    fun setFlashMode(flashMode: FlashMode)
    fun setTorchEnabled(enabled: Boolean)
    fun playShutterSound()
    fun playTimerTickSound()
    fun playStartRecordingSound()
    fun playStopRecordingSound()
    fun setGestureTriggerEnabled(enabled: Boolean)
    fun setOnGestureListener(listener: (GestureResult) -> Unit)

    /** Live sweep progress (main thread) between startPanorama and stopPanorama. */
    fun setOnPanoramaProgressListener(listener: (PanoramaProgress) -> Unit)

    /**
     * Device rotation as a [android.view.Surface] ROTATION_* constant. The UI is
     * portrait-locked, so this is what makes landscape photos/videos upright.
     */
    fun setTargetRotation(rotation: Int)

    /** Invoked on the main thread whenever a camera finishes binding (capabilities are then valid). */
    fun setOnCameraReadyListener(listener: () -> Unit)

    /** The cameras that can be opened right now; null while that isn't known (CameraX still starting, camera service down). */
    fun cameraFacings(): CameraFacings? = null

    /**
     * Invoked on the main thread at the start of every bind with [cameraFacings]. Binding another
     * camera from it replaces the bind that is starting.
     */
    fun setOnCameraFacingsListener(listener: (CameraFacings) -> Unit) = Unit

    /** Exposure compensation in device steps (see CameraHardwareCapabilities.exposureRange). */
    fun setExposureCompensation(index: Int)

    /** Called (main thread) when the scene becomes dark enough to suggest Night mode, and when it brightens again. */
    fun setOnLowLightListener(listener: (Boolean) -> Unit)

    /**
     * Progress (main thread, 0..1, non-decreasing per capture) of slow multi-frame captures
     * (Night / Auto Night, Long exposure, HDR): metering, frames received, merge, save.
     * Single-frame captures report nothing.
     */
    fun setOnCaptureProgressListener(listener: (Float) -> Unit)

    /**
     * Stages (main thread) of a capture whose pipeline has CapturePipeline.showsHoldStillUi
     * (Night / Auto Night): metering, exposing with the estimated time left (re-reported as
     * frames arrive), then processing. Other captures report nothing.
     */
    fun setOnCaptureStageListener(listener: (CaptureStage) -> Unit)

    /**
     * Called at the touch, right before [capturePhoto], when that will run a hold-still capture:
     * how long the phone will have to be held still, for the countdown's first frame (the stages
     * reported later refine it). [touchNs]: System.nanoTime of the touch. Null when unknown.
     */
    fun expectHold(touchNs: Long): CaptureStage?

    /**
     * Night only: the merge so far (main thread), small, upright in portrait and not mirrored,
     * as frames join it (NightPreviewPacer: fewer on slow phones). The viewfinder shows it instead
     * of the raw dark frames. Not rendered while [isShown] (any thread) says that nothing shows it.
     */
    fun setOnNightPreviewListener(isShown: () -> Boolean, listener: (android.graphics.Bitmap) -> Unit)

    /**
     * Ends the frame burst of the running multi-frame capture now and merges what it has (a
     * few frames at least); the photo still arrives through [capturePhoto]'s callbacks. Does
     * nothing when no such capture is running or it is already merging.
     */
    fun finishCaptureEarly()

    /**
     * Live QR/barcode scanning updates (main thread) while scanning is active (PHOTO mode and
     * prefs.scanQrCodes); [CodeScanFrame.EMPTY] when scanning stops.
     */
    fun setOnCodeScanListener(listener: (CodeScanFrame) -> Unit)

    /**
     * Live face boxes (main thread) while in PORTRAIT mode, for the viewfinder overlay;
     * [PortraitFaceFrame.EMPTY] whenever the camera rebinds.
     */
    fun setOnPortraitFacesListener(listener: (PortraitFaceFrame) -> Unit)

    /**
     * Faces from the camera's own face detection (main thread), with every preview capture
     * result that has faces (and the first without), plus one update per bind carrying the
     * session geometry ([com.fearmikey.camera.data.engine.analysis.SensorFaces.supported] false
     * when the camera has no face detection). Camera2-only pipelines send nothing.
     */
    fun setOnSensorFacesListener(listener: (com.fearmikey.camera.data.engine.analysis.SensorFaces) -> Unit)

    /**
     * Live document outline (main thread) while in SCAN mode, for the viewfinder overlay;
     * [DocumentFrame.EMPTY] whenever the camera rebinds.
     */
    fun setOnDocumentListener(listener: (DocumentFrame) -> Unit) = Unit

    /**
     * Scan mode: takes a photo into memory (upright, cropped to the viewfinder) and looks for the
     * document in it. [onCaptured] (main thread) gets the photo and the outline, null when none
     * was found. Nothing is saved yet. [onTaken]: as in [capturePhoto].
     */
    fun captureDocument(
        onCaptured: (Bitmap, com.fearmikey.camera.domain.model.DetectedDocument?) -> Unit,
        onError: (Exception) -> Unit,
        onTaken: () -> Unit = {},
    ) {
        onError(UnsupportedOperationException("Scanning isn't available"))
    }

    /** Saves a finished scan as a JPEG; [onSuccess] (main thread) gets its URI. */
    fun saveDocument(page: Bitmap, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Scanning isn't available"))
    }

    /**
     * Called (main thread) when the capture in progress no longer needs the camera or the
     * shutter: its photo is finished in the background and still arrives through
     * [capturePhoto]'s onSuccess/onError. Portrait hands off once the frame is in memory, so the
     * next shot can be taken while the last one is blurred and saved.
     */
    fun setOnCaptureHandedOffListener(listener: () -> Unit)

    /**
     * Called (main thread) after a RAW + JPEG photo was saved as a JPEG only, because the camera
     * didn't deliver the RAW file (domain/model/RawFallback.kt).
     */
    fun setOnRawSkippedListener(listener: () -> Unit) = Unit

    /**
     * The next Photo shot is taken as a Zoom Enhance burst (CapturePipeline.ZOOM_BURST, see
     * domain/model/ZoomBurst.kt): Zoom Enhance is on and the zoom is far enough past a lens. The
     * ViewModel asks at the shutter, so the capture counts as a Camera2 one while it runs.
     */
    fun plansZoomBurst(): Boolean

    /**
     * What Astro mode can do on the current lens (manual sensor, real exposure range, RAW,
     * exact Kelvin), or null when unknown. Reads camera characteristics: call off the main thread.
     */
    fun getAstroCapabilities(): AstroCapabilities? = null

    /**
     * Starts an Astro interval session (star trails) with [config] on the current lens. Events
     * arrive on the main thread; exactly one [AstroEvent.Finished] ends every session,
     * including failed starts.
     */
    fun startAstro(config: AstroConfig, onEvent: (AstroEvent) -> Unit) {
        onEvent(AstroEvent.Finished(0, null, UnsupportedOperationException("Astro needs Camera2")))
    }

    /** Ends the running Astro session (keeps the frames already taken). */
    fun stopAstro() = Unit

    /**
     * Rear lenses photo and video can switch to besides the default back camera, because it
     * can't reach them by zooming (LensCatalog / LensRow.extraLenses); empty on most phones.
     * Bind one with LensSelectors.forId. Reads camera characteristics: call off the main thread.
     */
    fun getRearLenses(): List<RearLens>

    /**
     * Video on the bound lens records through Camera2, because CameraX has no recorder
     * qualities (CamcorderProfile) for it: the UI shows the Camera2 recording preview while
     * recording, and zoom, snapshots and the CameraX-only video options don't apply. Known once
     * the camera is ready.
     */
    val videoNeedsCamera2: Boolean

    fun unbind()
}
