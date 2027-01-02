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
import com.fearmikey.camera.domain.model.CameraFaceBoxes
import com.fearmikey.camera.domain.model.CameraFaceHistory
import com.fearmikey.camera.domain.model.FaceConfirmation
import com.fearmikey.camera.domain.model.HandLandmarks
import com.fearmikey.camera.domain.model.HandPose
import com.fearmikey.camera.domain.model.HandTracker
import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.PalmCandidate
import com.fearmikey.camera.domain.model.PalmCandidates
import com.fearmikey.camera.domain.model.PalmRegions
import com.fearmikey.camera.domain.model.PalmTriggerPolicy
import java.nio.ByteBuffer
import java.util.Locale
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
    /**
     * The camera's own faces for a frame's sensor timestamp (SensorFaceDetection.facesFor), or
     * null to search them with FaceLocator; null = always FaceLocator.
     */
    private val cameraFaces: ((Long) -> CameraFaceHistory.Sample?)? = null,
    /** MediaPipe-style hand tracking between palm detector runs ([HandTracker]); off = detect every frame. */
    private val trackHands: Boolean = true,
    private val onGestureTriggered: (GestureResult) -> Unit,
) : ImageAnalysis.Analyzer {

    private val policy = PalmTriggerPolicy()
    private val tracker = HandTracker()
    private var frameCounter = 0
    private val stats = FrameStats()

    init {
        Log.i(
            TAG,
            "Palm timer: analyzer bound (network model ${if (modelTried) (if (modelLoaded) "loaded" else "unavailable") else "loads with the first frame"}, " +
                "hand landmark model ${if (handModelTried) (if (handModelLoaded) "loaded" else "unavailable") else "loads with the first frame"})",
        )
    }
    private var analyzedFrames = 0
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
    /** The analyzed frame's sensor timestamp, matched against the camera's face results. */
    private var frameSensorNs = 0L
    /** Analyzed frames whose faces came from the camera since the last timing log. */
    private var cameraFaceFrames = 0
    private var usingCameraFaces: Boolean? = null
    /** The camera takes doorways and lamps for faces: FaceLocator has to agree twice. */
    private val confirmation = FaceConfirmation(hits = 2)
    /** The same for faces FaceLocator finds on its own, where the camera has no face detection. */
    private val ownFaces = FaceConfirmation(hits = 3)
    private var lastConfirmNs = 0L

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
            // Every frame while a hand is tracked (only the landmark network runs) or while the
            // camera supplies the faces; every SEARCH_SKIP-th while the palm detector and
            // FaceLocator search (see the companion).
            val everyFrame = tracker.tracks.isNotEmpty() || usingCameraFaces == true
            if (!everyFrame && frameCounter % SEARCH_SKIP != 0) return
            frameNs = System.nanoTime()
            frameSensorNs = image.imageInfo.timestamp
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
            confirmation.clear()
            ownFaces.clear()
            policy.resetHold()
            tracker.reset()
        }

        val now = System.currentTimeMillis()
        val started = android.os.SystemClock.elapsedRealtimeNanos()
        // While a hand is tracked FaceLocator only runs on palm detector frames (the last faces
        // stay valid for FACE_TIMEOUT_MS); the camera's faces are free and taken every frame.
        val trackingFrame = trackHands && !tracker.needsDetection()
        val faceStart = System.nanoTime()
        val faces = if (trackingFrame && cameraFaces?.invoke(frameSensorNs) == null) {
            listOfNotNull(trackedFace) + otherFaces
        } else {
            findFaces(raw, rotation)
        }
        stats.faceMs += (System.nanoTime() - faceStart) / 1e6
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
            val landmarksReady = handModelReady(loadHandModel)
            var candidates: List<PalmCandidate>? = null
            var landmarksOf: Map<PalmCandidate, HandLandmarks> = emptyMap()
            var regions = 0
            var verified: Verified? = null
            if (trackHands && landmarksReady && !tracker.needsDetection()) {
                // Tracking frame: only the landmark network, on crops predicted from the last frame.
                val packed = NativeVisionBridge.nativeHandLandmarks(frame, tracker.requests(frame.width, frame.height))
                stats.landmarkMs += packed?.firstOrNull()?.toDouble() ?: 0.0
                tracker.onTracked(HandLandmarks.parse(packed))
                if (tracker.tracks.isNotEmpty()) {
                    stats.trackedFrames++
                    val pairs = tracker.tracks.map { t ->
                        HandTracker.candidateFrom(t.landmarks, t.score, HandPose.judge(t.landmarks).open, frame.width, frame.height) to t.landmarks
                    }
                    candidates = pairs.map { it.first }
                    landmarksOf = pairs.toMap()
                }
                // Every hand lost: look for hands in this same frame.
            }
            if (candidates == null) {
                val palmRegions = PalmRegions.regions(faceBox?.toNorm(), frame.width, frame.height)
                regions = palmRegions.size
                val packed = NativeVisionBridge.nativeDetectPalms(
                    frame,
                    palmRegions.flatMap { listOf(it.left, it.top, it.right, it.bottom) }.toFloatArray(),
                    MIN_NETWORK_SCORE,
                )
                stats.detectorMs += packed?.firstOrNull()?.toDouble() ?: 0.0
                stats.detectorFrames++
                val v = verifyWithLandmarks(frame, PalmCandidates.parse(packed), faces)
                verified = v
                stats.landmarkMs += v.landmarkMs
                var all = v.candidates
                val lm = HashMap(v.landmarks)
                if (trackHands && landmarksReady) {
                    tracker.onDetection(v.landmarks.map { (c, l) -> c to l })
                    // A tracked hand the detector missed this frame: follow it with the landmarks.
                    val orphans = tracker.orphans()
                    if (orphans.isNotEmpty()) {
                        val req = FloatArray(orphans.size * 8)
                        orphans.forEachIndexed { i, t -> HandTracker.requestFor(t.landmarks, t.vx, t.vy, frame.width, frame.height).copyInto(req, i * 8) }
                        val packedLm = NativeVisionBridge.nativeHandLandmarks(frame, req)
                        stats.landmarkMs += packedLm?.firstOrNull()?.toDouble() ?: 0.0
                        val before = tracker.tracks.size
                        tracker.onOrphansTracked(HandLandmarks.parse(packedLm))
                        val extraTracks = tracker.tracks.drop(before)
                        all = all + extraTracks.map { t ->
                            HandTracker.candidateFrom(t.landmarks, t.score, HandPose.judge(t.landmarks).open, frame.width, frame.height)
                                .also { c -> lm[c] = t.landmarks }
                        }
                    }
                }
                candidates = all
                landmarksOf = lm
            }
            val decision = policy.update(now, candidates, faces, frame.width, frame.height)
            logTiming(started, verified, candidates, regions, faceBox != null, decision.triggered)
            // The hand box comes from the landmarks where there are any (tighter and steadier than
            // the palm detector's), else from the palm detector.
            val box = decision.hand?.let { c ->
                landmarksOf[c]?.let { HandTracker.handBox(it, frame.width, frame.height) } ?: c.hand
            }
            val hand = box?.let { RectF(it.left, it.top, it.right, it.bottom) }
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
    private class Verified(
        val candidates: List<PalmCandidate>,
        val landmarkMs: Double,
        val checked: Int,
        val byLandmarks: Boolean,
        /** The checked palms (as in [candidates]) with their landmarks. */
        val landmarks: Map<PalmCandidate, HandLandmarks> = emptyMap(),
    )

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
        val judged = palms.mapIndexed { i, c -> c.copy(open = open[i]) }
        val withLandmarks = HashMap<PalmCandidate, HandLandmarks>()
        picked.forEachIndexed { k, i -> hands.getOrNull(k)?.let { withLandmarks[judged[i]] = it } }
        return Verified(
            judged,
            packed?.firstOrNull()?.toDouble() ?: 0.0,
            picked.size,
            true,
            withLandmarks,
        )
    }

    /**
     * Once a second (tag GestureAnalyzer): analyzed frames per second and the average time per
     * analyzed frame, split into the palm detector, the hand landmarks and the face search, how
     * many frames only tracked hands, and where the faces came from. Plus each firing.
     */
    private fun logTiming(
        started: Long,
        verified: Verified?,
        candidates: List<PalmCandidate>,
        regions: Int,
        face: Boolean,
        triggered: Boolean,
    ) {
        val frameMs = (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1e6
        analyzedFrames++
        stats.frames++
        stats.frameMs += frameMs
        if (verified != null) handsChecked += verified.checked
        if (triggered) {
            Log.i(TAG, "Palm timer: open hand held, firing (score ${"%.2f".format(Locale.US, candidates.maxOfOrNull { it.score } ?: 0f)})")
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (stats.windowStartMs == 0L) stats.windowStartMs = nowMs
        val elapsed = nowMs - stats.windowStartMs
        if (elapsed < 1000L) return
        val n = stats.frames.coerceAtLeast(1)
        Log.i(
            TAG,
            ("Palm timer: %.1f fps analyzed, %.1f ms per frame (palm detector %.1f in %d frames, hand landmarks %.1f, faces %.1f), " +
                "%d/%d frames tracking only, faces from %s (camera in %d/%d), last: %d region(s), %d hand(s), %d open, face=%b")
                .format(
                    Locale.US,
                    stats.frames * 1000.0 / elapsed, stats.frameMs / n, stats.detectorMs / n, stats.detectorFrames,
                    stats.landmarkMs / n, stats.faceMs / n, stats.trackedFrames, stats.frames,
                    if (usingCameraFaces == true) "the camera" else "FaceLocator", cameraFaceFrames, stats.frames,
                    regions, candidates.size, candidates.count { it.open }, face,
                ),
        )
        stats.reset(nowMs)
        cameraFaceFrames = 0
        handsChecked = 0
    }

    /** Timing totals over the current one-second window. */
    private class FrameStats {
        var windowStartMs = 0L
        var frames = 0
        var frameMs = 0.0
        var detectorMs = 0.0
        var detectorFrames = 0
        var landmarkMs = 0.0
        var faceMs = 0.0
        var trackedFrames = 0

        fun reset(nowMs: Long) {
            windowStartMs = nowMs
            frames = 0; frameMs = 0.0; detectorMs = 0.0; detectorFrames = 0; landmarkMs = 0.0; faceMs = 0.0; trackedFrames = 0
        }
    }

    /** Faces (largest first) normalized in the upright frame; empty if none. */
    private fun findFaces(raw: Bitmap, rotation: Int): List<RectF> {
        // The camera's own face detection, when it reports faces: same head boxes as FaceLocator's
        // (CameraFaceBoxes), at no cost here. FaceLocator stays the fallback.
        val sample = cameraFaces?.invoke(frameSensorNs)
        if (usingCameraFaces != (sample != null)) {
            usingCameraFaces = sample != null
            Log.i(TAG, "Palm timer: faces from ${if (sample != null) "the camera's face detection" else "FaceLocator"}")
        }
        if (sample != null) {
            cameraFaceFrames++
            val boxes = CameraFaceBoxes.toUprightHeadBoxes(sample.faces, sample.cropWidth, sample.cropHeight, raw.width, raw.height, rotation)
            val confirmed = confirmation.filter(boxes, frameNs)
            if (confirmed.size == boxes.size || frameNs - lastConfirmNs < CONFIRM_EVERY_NS) return confirmed.map { it.toRectF() }
            lastConfirmNs = frameNs
            confirmation.confirm((boxes - confirmed.toSet()).filter { looksLikeFace(raw, rotation, it) }, frameNs)
            return confirmation.filter(boxes, frameNs).map { it.toRectF() }
        }
        val own = searchAlone(raw, rotation)
        ownFaces.confirm(own.map { it.toNorm() }, frameNs)
        return ownFaces.filter(own.map { it.toNorm() }, frameNs).map { it.toRectF() }
    }

    /** FaceLocator over the whole frame, or around the face it follows. */
    private fun searchAlone(raw: Bitmap, rotation: Int): List<RectF> {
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

    private fun NormRect.toRectF() = RectF(left, top, right, bottom)

    /** Whether FaceLocator finds a face in the camera's face box [head] too. A few milliseconds. */
    private fun looksLikeFace(raw: Bitmap, rotation: Int, head: NormRect): Boolean {
        // Twice the box: what FaceLocator needs around the eyes, and room for a box that is a bit off.
        val turned = rotation % 180 != 0
        val w = (if (turned) raw.height else raw.width).toFloat()
        val h = (if (turned) raw.width else raw.height).toFloat()
        val side = maxOf(head.width * w, head.height * h)
        val area = RectF(head.centerX - side / w, head.centerY - side / h, head.centerX + side / w, head.centerY + side / h)
        if (!area.intersect(0f, 0f, 1f, 1f)) return false
        return searchFaces(raw, rotation, area, CONFIRM_MAX_SIDE).any { FaceConfirmation.same(it.toNorm(), head) }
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
         * While searching with the palm detector and FaceLocator: every 2nd frame (the palm network
         * takes ~15 ms estimated on a Pixel plus FaceLocator's search). While a hand is tracked
         * (only the hand landmark network, ~6 ms a hand on a Pixel) or the camera supplies the
         * faces, every frame. PalmTriggerPolicy's hold is timed, so the cadence doesn't change when
         * it fires.
         */
        private const val SEARCH_SKIP = 2
        private const val FACE_TIMEOUT_MS = 2000L

        /** How often an unconfirmed camera face is looked at, and at which size. */
        private const val CONFIRM_EVERY_NS = 150_000_000L
        private const val CONFIRM_MAX_SIDE = 180
        /** The network's own floor; [PalmTriggerPolicy] asks for more. */
        private const val MIN_NETWORK_SCORE = 0.5f
        /** The upright frame handed to the network (the analysis stream is 1280 x 960). */
        private const val UPRIGHT_MAX_SIDE = 1280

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
