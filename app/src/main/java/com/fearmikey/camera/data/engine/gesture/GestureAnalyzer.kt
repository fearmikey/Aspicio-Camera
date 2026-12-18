package com.fearmikey.camera.data.engine.gesture

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.compose.ui.geometry.Rect
import com.fearmikey.camera.data.engine.analysis.normalizeDegrees
import com.fearmikey.camera.data.engine.analysis.rotateNormalized
import com.fearmikey.camera.data.engine.processing.FaceLocator
import com.fearmikey.camera.data.engine.processing.NativeVisionBridge
import com.fearmikey.camera.domain.model.HandLandmarks
import com.fearmikey.camera.domain.model.HandPose
import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.PalmCandidate
import com.fearmikey.camera.domain.model.PalmCandidates
import com.fearmikey.camera.domain.model.PalmRegions
import com.fearmikey.camera.domain.model.PalmTriggerPolicy
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Palm-timer analyzer:
 *  1. MediaPipe's palm detection network (palm_detection_full.onnx, Apache-2.0, run with ONNX
 *     Runtime in PalmDetector.cpp) finds palms in the whole upright frame, plus a square around
 *     a far face ([PalmRegions]). No face is needed: a clear, large open hand counts on its own.
 *  2. MediaPipe's hand landmark network (hand_landmark_full.onnx, Apache-2.0, HandLandmarks.cpp)
 *     finds the 21 finger joints of the best palms that could trigger (at most two a frame,
 *     [PalmTriggerPolicy.toVerify]), and [HandPose] decides from them whether the hand is open
 *     with the palm toward the camera: all four fingers straight, the thumb out. Peace signs,
 *     pointing fingers, crossed fingers and thumbs-up don't pass. Without that model the palm
 *     detector's own color/edge check (fingers out, seen from the front) decides instead.
 *  3. Android's framework face detector still runs: a visible face ties the hand to a person
 *     (within reach, a plausible size) and points the network at people a few meters away.
 *  4. [PalmTriggerPolicy] fires once an open hand has been held up for about half a second over
 *     several analyzed frames, a missed frame or two allowed; then an 8 s cooldown.
 * Without the model (it failed to load) it falls back to the older detector: an OpenCV skin
 * model calibrated from the face, which needs a face and a posed hand (PalmHeuristic.cpp).
 *
 * Orientation: detection runs on the frame turned by the image rotation plus [deviceRotation],
 * so people are upright however the phone is held (the UI is locked to portrait, and both the
 * face detector and the "fingers point up" test need upright people). Reported boxes are
 * mapped back to the portrait viewfinder frame the HUD draws in.
 *
 * Distance: faces are searched at [NEAR_MAX_SIDE] px and, every other analyzed frame while
 * none is found, at [FAR_MAX_SIDE] px. A found face is then tracked in a window around it at
 * full analysis resolution. Only the frame and crops are rotated/scaled.
 *
 * Expects RGBA_8888 frames from [ImageAnalysis].
 */
class GestureAnalyzer(
    /** Extra clockwise rotation (0/90/180/270) that turns the portrait frame upright in the world. */
    private val deviceRotation: () -> Int = { 0 },
    /** The palm detection model's bytes (a direct buffer), read once per process; null = none. */
    private val loadPalmModel: (() -> ByteBuffer?)? = null,
    /** The hand landmark model's bytes (a direct buffer), read once per process; null = none. */
    private val loadHandModel: (() -> ByteBuffer?)? = null,
    private val onGestureTriggered: (GestureResult) -> Unit,
) : ImageAnalysis.Analyzer {

    private val policy = PalmTriggerPolicy()
    private var frameCounter = 0

    init {
        Log.i(
            TAG,
            "Palm timer: analyzer bound (network model ${if (modelTried) (if (modelLoaded) "loaded" else "unavailable") else "loads with the first frame"}, " +
                "hand landmark model ${if (handModelTried) (if (handModelLoaded) "loaded" else "unavailable") else "loads with the first frame"})",
        )
    }
    private var analyzedFrames = 0
    private var timingSum = 0.0
    private var networkSum = 0.0
    private var landmarkSum = 0.0
    private var handsChecked = 0

    /** Last face, normalized in the upright (world) frame. */
    private var trackedFace: RectF? = null
    /** Other people found with it (same frame); the palm detector ignores their skin. */
    private var otherFaces: List<RectF> = emptyList()
    private var lastFaceTimestamp = 0L
    private var lastRotation = -1
    private var farPass = false
    /** The analyzed frame's portrait viewfinder size and start time, for [GestureResult]. */
    private var frameW = 0
    private var frameH = 0
    private var frameNs = 0L

    override fun analyze(image: ImageProxy) {
        try {
            processFrame(image)
        } finally {
            image.close()
        }
    }

    /** Processes a frame without closing it (used by [com.fearmikey.camera.data.engine.analysis.FrameAnalysisRouter]). */
    fun processFrame(image: ImageProxy) {
        try {
            frameCounter++
            if (frameCounter % FRAME_SKIP != 0) return
            frameNs = System.nanoTime()
            val portraitTurn = image.imageInfo.rotationDegrees % 180 != 0
            frameW = if (portraitTurn) image.height else image.width
            frameH = if (portraitTurn) image.width else image.height

            val raw = try {
                image.toBitmap()
            } catch (e: Exception) {
                return
            }
            try {
                val extra = normalizeDegrees(deviceRotation())
                val rotation = normalizeDegrees(image.imageInfo.rotationDegrees + extra)
                process(raw, rotation, extra)
            } finally {
                raw.recycle()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Analysis failed: ${e.message}")
        }
    }

    /**
     * [raw] is the frame as delivered (sensor orientation); turning it clockwise by [rotation]
     * makes it upright in the world, and [extra] is the part of that beyond the portrait frame.
     */
    private fun process(raw: Bitmap, rotation: Int, extra: Int) {
        if (rotation != lastRotation) {
            // The phone was turned: old coordinates no longer mean anything.
            lastRotation = rotation
            trackedFace = null
            otherFaces = emptyList()
            policy.resetHold()
        }

        val now = System.currentTimeMillis()
        val started = android.os.SystemClock.elapsedRealtimeNanos()
        val faces = findFaces(raw, rotation)
        val face = faces.firstOrNull()
        if (face != null) {
            trackedFace = face
            otherFaces = faces.drop(1)
            lastFaceTimestamp = now
        } else if (now - lastFaceTimestamp > FACE_TIMEOUT_MS) {
            trackedFace = null
            otherFaces = emptyList()
        }
        val faceBox = trackedFace
        val knownFaces = listOfNotNull(faceBox) + otherFaces

        if (palmModelReady(loadPalmModel)) {
            processWithNetwork(raw, rotation, extra, now, faceBox, knownFaces, started)
            return
        }

        // Fallback without the model: the skin heuristic, which needs a face.
        if (faceBox == null) {
            policy.update(now, emptyList(), emptyList(), 1, 1)
            onGestureTriggered(result(null, null, false))
            return
        }
        val handBox = findPalm(raw, rotation, faceBox)
        val uprightW = if (rotation % 180 == 0) raw.width else raw.height
        val uprightH = if (rotation % 180 == 0) raw.height else raw.width
        // The heuristic only reports open, posed hands: hand it to the policy as such (its box
        // is the whole hand, about twice the palm's length).
        val candidates = listOfNotNull(handBox?.let { box ->
            PalmCandidate(
                score = 1f, palm = box.toNorm(), hand = box.toNorm(),
                centerX = box.centerX(), centerY = box.centerY(),
                palmPx = box.height() * uprightH / 2f, upright = 1f, open = true,
            )
        })
        val decision = policy.update(now, candidates, knownFaces.map { it.toNorm() }, uprightW, uprightH)
        onGestureTriggered(
            result(handBox?.let { toDisplay(it, extra) }, face?.let { toDisplay(faceBox, extra) }, decision.triggered)
        )
    }

    private fun processWithNetwork(
        raw: Bitmap,
        rotation: Int,
        extra: Int,
        now: Long,
        faceBox: RectF?,
        knownFaces: List<RectF>,
        started: Long,
    ) {
        val (frame, area) = cropUpright(raw, rotation, RectF(0f, 0f, 1f, 1f), UPRIGHT_MAX_SIDE) ?: return
        try {
            // Faces in the frame's own coordinates (it covers the whole upright frame: area = 0..1).
            val faces = knownFaces.map { it.toNorm() }
            val regions = PalmRegions.regions(faceBox?.toNorm(), frame.width, frame.height)
            val packed = NativeVisionBridge.nativeDetectPalms(
                frame,
                regions.flatMap { listOf(it.left, it.top, it.right, it.bottom) }.toFloatArray(),
                MIN_NETWORK_SCORE,
            )
            val verified = verifyWithLandmarks(frame, PalmCandidates.parse(packed), faces)
            val candidates = verified.candidates
            val decision = policy.update(now, candidates, faces, frame.width, frame.height)
            logTiming(started, packed, verified, regions.size, faceBox != null, decision.triggered)
            val hand = decision.hand?.hand?.let { RectF(it.left, it.top, it.right, it.bottom) }
            onGestureTriggered(
                result(
                    hand?.let { toDisplay(area.subRect(it), extra) },
                    faceBox?.let { toDisplay(it, extra) },
                    decision.triggered,
                )
            )
        } finally {
            if (frame !== raw) frame.recycle()
        }
    }

    /** Palms after the hand landmark check, with what it cost. */
    private class Verified(val candidates: List<PalmCandidate>, val landmarkMs: Double, val checked: Int, val byLandmarks: Boolean)

    /**
     * Replaces each palm's open verdict with the hand landmarks' ([HandPose]) for the palms that
     * could trigger ([PalmTriggerPolicy.toVerify], at most two); every other palm counts as not
     * open. Without the hand landmark model the palm detector's own verdict stays.
     */
    private fun verifyWithLandmarks(frame: Bitmap, palms: List<PalmCandidate>, faces: List<NormRect>): Verified {
        // Loaded with the first frame (not the first palm), so a failure shows up in the log at once.
        val landmarks = handModelReady(loadHandModel)
        if (palms.isEmpty() || !landmarks) return Verified(palms, 0.0, 0, landmarks)
        val picked = policy.toVerify(palms, faces, frame.width, frame.height)
        if (picked.isEmpty()) return Verified(palms.map { it.copy(open = false) }, 0.0, 0, true)
        val request = FloatArray(picked.size * 8)
        picked.forEachIndexed { k, i ->
            val c = palms[i]
            floatArrayOf(c.palm.left, c.palm.top, c.palm.right, c.palm.bottom, c.wristX, c.wristY, c.middleBaseX, c.middleBaseY)
                .copyInto(request, k * 8)
        }
        val packed = NativeVisionBridge.nativeHandLandmarks(frame, request)
        val hands = HandLandmarks.parse(packed)
        val open = BooleanArray(palms.size)
        picked.forEachIndexed { k, i ->
            open[i] = hands.getOrNull(k)?.let { HandPose.judge(it).open } ?: false
        }
        return Verified(
            palms.mapIndexed { i, c -> c.copy(open = open[i]) },
            packed?.firstOrNull()?.toDouble() ?: 0.0,
            picked.size,
            true,
        )
    }

    /** Every [LOG_EVERY] analyzed frames: average frame and network times (tag GestureAnalyzer). */
    private fun logTiming(
        started: Long,
        packed: FloatArray?,
        verified: Verified,
        regions: Int,
        face: Boolean,
        triggered: Boolean,
    ) {
        val candidates = verified.candidates
        val frameMs = (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1e6
        analyzedFrames++
        timingSum += frameMs
        networkSum += packed?.firstOrNull()?.toDouble() ?: 0.0
        landmarkSum += verified.landmarkMs
        handsChecked += verified.checked
        if (triggered) {
            Log.i(TAG, "Palm timer: open hand held, firing (score ${"%.2f".format(candidates.maxOfOrNull { it.score } ?: 0f)})")
        }
        if (analyzedFrames % LOG_EVERY == 0) {
            Log.i(
                TAG,
                ("Palm timer: %.1f ms per analyzed frame (palm network %.1f ms, hand landmarks %.1f ms for %d hand(s) in %d frames), " +
                    "last: %d region(s), %d palm(s), %d open (%s), face=%b")
                    .format(
                        timingSum / LOG_EVERY, networkSum / LOG_EVERY, landmarkSum / LOG_EVERY, handsChecked, LOG_EVERY,
                        regions, candidates.size, candidates.count { it.open },
                        if (verified.byLandmarks) "landmarks" else "palm check", face,
                    ),
            )
            timingSum = 0.0
            networkSum = 0.0
            landmarkSum = 0.0
            handsChecked = 0
        }
    }

    /** Faces (largest first) normalized in the upright frame; empty if none. */
    private fun findFaces(raw: Bitmap, rotation: Int): List<RectF> {
        trackedFace?.let { last ->
            // Track: a window around the last face, at up to full analysis resolution.
            val w = last.width()
            val h = last.height()
            val window = RectF(last.left - 2f * w, last.top - 1.5f * h, last.right + 2f * w, last.bottom + 1.5f * h)
            searchFaces(raw, rotation, window, TRACK_MAX_SIDE).takeIf { it.isNotEmpty() }?.let { return it }
        }
        farPass = !farPass
        val full = RectF(0f, 0f, 1f, 1f)
        return searchFaces(raw, rotation, full, NEAR_MAX_SIDE).takeIf { it.isNotEmpty() }
            ?: if (farPass) searchFaces(raw, rotation, full, FAR_MAX_SIDE) else emptyList()
    }

    private fun searchFaces(raw: Bitmap, rotation: Int, region: RectF, maxSide: Int): List<RectF> {
        val (crop, area) = cropUpright(raw, rotation, region, maxSide) ?: return emptyList()
        try {
            return FaceLocator.findFaces(crop, maxSide).map { area.subRect(it) }
        } finally {
            if (crop !== raw) crop.recycle()
        }
    }

    /** Open palm near [face] (both normalized in the upright frame), or null. */
    private fun findPalm(raw: Bitmap, rotation: Int, face: RectF): RectF? {
        val fw = face.width()
        val fh = face.height()
        // Hands are held beside or above the head, within a few face widths of it.
        val roi = RectF(face.left - 4f * fw, face.top - 2.5f * fh, face.right + 4f * fw, face.bottom + 2.5f * fh)
        val uprightW = if (rotation % 180 == 0) raw.width else raw.height
        val facePx = fw * uprightW
        if (facePx < 4f) return null
        val maxScale = FACE_TARGET_PX / facePx
        val (crop, area) = cropUpright(raw, rotation, roi, PALM_MAX_SIDE, maxScale) ?: return null
        try {
            fun RectF.inCrop() = RectF(
                (left - area.left) / area.width(), (top - area.top) / area.height(),
                (right - area.left) / area.width(), (bottom - area.top) / area.height(),
            )
            val f = face.inCrop()
            val others = otherFaces.map { it.inCrop() }
                .filter { it.right > 0f && it.left < 1f && it.bottom > 0f && it.top < 1f }
                .flatMap { listOf(it.left, it.top, it.right, it.bottom) }
                .toFloatArray()
            val palm = NativeVisionBridge.nativeDetectOpenPalm(
                crop, f.left, f.top, f.right, f.bottom, others.takeIf { it.isNotEmpty() }
            ) ?: return null
            return area.subRect(RectF(palm[0], palm[1], palm[2], palm[3]))
        } finally {
            if (crop !== raw) crop.recycle()
        }
    }

    /**
     * Cuts [region] (normalized, upright frame; clipped to the frame) out of [raw], turned
     * upright and scaled by min(1, [maxScale], [maxSide] / longer side). Returns the ARGB_8888
     * crop (may be [raw] itself) and the clipped region it covers, or null if it is too small.
     */
    private fun cropUpright(
        raw: Bitmap,
        rotation: Int,
        region: RectF,
        maxSide: Int,
        maxScale: Float = 1f,
    ): Pair<Bitmap, RectF>? {
        val rawRegion = rotateNormalized(region, 360 - rotation)
        val left = (rawRegion.left * raw.width).roundToInt().coerceIn(0, raw.width - 1)
        val top = (rawRegion.top * raw.height).roundToInt().coerceIn(0, raw.height - 1)
        val right = (rawRegion.right * raw.width).roundToInt().coerceIn(left + 1, raw.width)
        val bottom = (rawRegion.bottom * raw.height).roundToInt().coerceIn(top + 1, raw.height)
        val w = right - left
        val h = bottom - top
        if (w < MIN_CROP_PX || h < MIN_CROP_PX) return null

        val scale = minOf(1f, maxScale, maxSide.toFloat() / maxOf(w, h))
        val m = Matrix().apply {
            postScale(scale, scale)
            postRotate(rotation.toFloat())
        }
        val out = Bitmap.createBitmap(raw, left, top, w, h, m, true)
        val argb = if (out.config == Bitmap.Config.ARGB_8888) {
            out
        } else {
            out.copy(Bitmap.Config.ARGB_8888, false).also { if (out !== raw) out.recycle() }
        }
        // The region actually covered, back in the upright frame.
        val covered = RectF(
            left.toFloat() / raw.width, top.toFloat() / raw.height,
            right.toFloat() / raw.width, bottom.toFloat() / raw.height,
        )
        return argb to rotateNormalized(covered, rotation)
    }

    private fun result(hand: Rect?, face: Rect?, triggered: Boolean) =
        GestureResult(hand, face, triggered, frameW, frameH, frameNs)

    /** Upright-frame box -> portrait viewfinder frame (undoes the [deviceRotation] part). */
    private fun toDisplay(r: RectF, extra: Int): Rect {
        val d = rotateNormalized(r, 360 - extra)
        return Rect(d.left, d.top, d.right, d.bottom)
    }

    fun close() {
        // The networks' sessions stay loaded for the next analyzer (palm ~5 MB, hand landmarks ~11 MB).
        Log.i(TAG, "Palm timer: analyzer closed ($analyzedFrames frames analyzed)")
    }

    companion object {
        private const val TAG = "GestureAnalyzer"
        /**
         * Every 2nd frame (about 15 a second at most): the palm network takes ~12 ms on a desktop
         * core pair and ~15 ms estimated on a Pixel, plus ~5 ms (~6 ms on a Pixel) per palm the
         * hand landmark network checks, at most two (tools/palm-harness), and the hold needs
         * several analyzed frames within its half second.
         */
        private const val FRAME_SKIP = 2
        private const val FACE_TIMEOUT_MS = 2000L
        /** The network's own floor; [PalmTriggerPolicy] asks for more. */
        private const val MIN_NETWORK_SCORE = 0.5f
        /** The upright frame handed to the network (the analysis stream is 1280 x 960). */
        private const val UPRIGHT_MAX_SIDE = 1280
        private const val LOG_EVERY = 30

        /** palm_detection_full.onnx under app/src/main/assets (see NOTICE.txt there). */
        const val PALM_MODEL_ASSET = "models/palm_detection_full.onnx"
        /** hand_landmark_full.onnx under app/src/main/assets (see NOTICE.txt there). */
        const val HAND_MODEL_ASSET = "models/hand_landmark_full.onnx"

        private val modelLock = Any()
        @Volatile private var modelTried = false
        @Volatile private var modelLoaded = false

        /** Loads the network once per process (on the analysis thread); false if it can't be. */
        private fun palmModelReady(load: (() -> ByteBuffer?)?): Boolean {
            if (modelTried) return modelLoaded
            synchronized(modelLock) {
                if (!modelTried) {
                    modelLoaded = try {
                        load?.invoke()?.let { NativeVisionBridge.nativeLoadPalmModel(it) } ?: false
                    } catch (e: Throwable) { // also OutOfMemoryError / UnsatisfiedLinkError
                        Log.w(TAG, "Cannot read the palm detection model: ${e.message}")
                        false
                    }
                    if (!modelLoaded) Log.w(TAG, "Palm timer: no palm detection model; using the skin heuristic")
                    modelTried = true
                }
            }
            return modelLoaded
        }

        @Volatile private var handModelTried = false
        @Volatile private var handModelLoaded = false

        /** Loads the hand landmark network once per process (on the analysis thread); false if it can't be. */
        private fun handModelReady(load: (() -> ByteBuffer?)?): Boolean {
            if (handModelTried) return handModelLoaded
            synchronized(modelLock) {
                if (!handModelTried) {
                    handModelLoaded = try {
                        load?.invoke()?.let { NativeVisionBridge.nativeLoadHandLandmarkModel(it) } ?: false
                    } catch (e: Throwable) { // also OutOfMemoryError / UnsatisfiedLinkError
                        Log.w(TAG, "Cannot read the hand landmark model: ${e.message}")
                        false
                    }
                    if (!handModelLoaded) Log.w(TAG, "Palm timer: no hand landmark model; the palm detector's own open-hand check decides")
                    handModelTried = true
                }
            }
            return handModelLoaded
        }

        private fun RectF.toNorm() = NormRect(left, top, right, bottom)

        /** Whole-frame face search; FaceLocator's default. */
        private const val NEAR_MAX_SIDE = 480
        /** Extra whole-frame pass for faces too small at [NEAR_MAX_SIDE] (people a few meters away). */
        private const val FAR_MAX_SIDE = 960
        private const val TRACK_MAX_SIDE = 480
        /** Face width the palm detector's thresholds and kernels work best at. */
        private const val FACE_TARGET_PX = 110f
        private const val PALM_MAX_SIDE = 640
        private const val MIN_CROP_PX = 16

        /** Maps [inner], normalized within this rect, to this rect's coordinate space. */
        private fun RectF.subRect(inner: RectF) = RectF(
            left + inner.left * width(),
            top + inner.top * height(),
            left + inner.right * width(),
            top + inner.bottom * height(),
        )
    }
}
