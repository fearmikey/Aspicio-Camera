package com.fearmikey.camera.ui.camera

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import com.fearmikey.camera.data.engine.analysis.SensorFaces
import com.fearmikey.camera.domain.model.FaceBoxShape
import com.fearmikey.camera.domain.model.FaceConfirmation
import com.fearmikey.camera.domain.model.FaceSourcePicker
import com.fearmikey.camera.domain.model.GridMode
import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.TrackedBox
import com.fearmikey.camera.domain.model.ViewfinderMapping
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

@Composable
fun HudOverlay(
    gridMode: GridMode,
    showLeveler: Boolean,
    levelFlow: StateFlow<LevelState>,
    focusFlow: StateFlow<FocusState?>,
    gestureFlow: StateFlow<GestureOverlayState>,
    isFrontCamera: Boolean = false,
    /** The palm timer's thin outline around the tracked face (Portrait draws its own brackets). */
    showGestureFace: Boolean = true,
    /** The camera's own face detection; its faces replace the analyzer's when available. */
    sensorFacesFlow: StateFlow<SensorFaces>? = null,
    /** Zoom past the camera's maximum (the preview is scaled by it around the center). */
    extendedZoom: () -> Float = { 1f },
    /** Which way is up for people on screen (CameraViewModel.orientationState), for camera face boxes. */
    faceUp: () -> Int = { 0 },
    modifier: Modifier = Modifier
) {
    // Read inside the levelers' draw phase, so ~50 Hz sensor updates don't recompose the HUD.
    val level = levelFlow.collectAsState()
    val isLandscape by remember { derivedStateOf { level.value.isLandscape } }
    val isFacingDown by remember { derivedStateOf { level.value.isFacingDown } }
    val focusPoint by focusFlow.collectAsState()

    Box(modifier = modifier) {
        if (gridMode != GridMode.OFF) {
            CameraGrid(gridMode)
        }
        
        // Like Pixel's framing hints: a horizon line only in landscape, and a bubble level
        // when shooting straight down.
        LevelerFade(visible = showLeveler && isLandscape) {
            HorizonLeveler(roll = { level.value.roll })
        }
        LevelerFade(visible = showLeveler && isFacingDown) {
            TopDownLeveler(tilt = { Offset(level.value.downTiltX, level.value.downTiltY) })
        }
        
        focusPoint?.let { state ->
            FocusRing(state = state)
        }

        PalmTimerBoxes(
            gestureFlow = gestureFlow,
            sensorFacesFlow = sensorFacesFlow,
            isFrontCamera = isFrontCamera,
            showFace = showGestureFace,
            extendedZoom = extendedZoom,
            faceUp = faceUp,
        )
    }
}

/**
 * The palm timer's boxes: the face it ties the hand to (neutral) and the open hand it follows
 * (accent; filled and pulsing once locked on). Analyzer results arrive about 15 times a second;
 * the trackers (One Euro filter + short prediction, [TrackedBox]) move the boxes every display
 * frame, hold them through a missed detection and fade them in and out. With the camera's own
 * face detection ([SensorFaces.supported]) the face box follows every preview frame instead.
 * Boxes are mapped to the viewfinder through the session geometry (analysis and preview can
 * have different aspect ratios), or as the analysis frame filling the view until it is known.
 */
@Composable
private fun PalmTimerBoxes(
    gestureFlow: StateFlow<GestureOverlayState>,
    sensorFacesFlow: StateFlow<SensorFaces>?,
    isFrontCamera: Boolean,
    showFace: Boolean,
    extendedZoom: () -> Float,
    faceUp: () -> Int,
) {
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val hands = rememberBoxTrackerState(factory = { TrackedBox(holdNs = HAND_HOLD_NS) })
    val faces = rememberBoxTrackerState(factory = { TrackedBox(holdNs = FACE_HOLD_NS) })
    val gesture = gestureFlow.collectAsState()
    val pending by remember { derivedStateOf { gesture.value.isTimerPending } }
    val latestSensor = remember { arrayOf<SensorFaces?>(null) }
    val front = rememberUpdatedState(isFrontCamera)
    val faceOn = rememberUpdatedState(showFace)
    val zoom = rememberUpdatedState(extendedZoom)
    val up = rememberUpdatedState(faceUp)

    fun toView(r: androidx.compose.ui.geometry.Rect, st: GestureOverlayState): FloatArray {
        val n = NormRect(r.left, r.top, r.right, r.bottom)
        val w = viewSize.width.toFloat()
        val h = viewSize.height.toFloat()
        val g = latestSensor[0]?.geometry?.takeIf { it.front == front.value }
        val m = if (g != null && st.frameWidth > 0) {
            ViewfinderMapping.analysisToView(n, st.frameWidth, st.frameHeight, g, w, h, zoom.value())
        } else {
            ViewfinderMapping.analysisToViewApprox(n, st.frameWidth, st.frameHeight, front.value, w, h, zoom.value())
        }
        return floatArrayOf(m.left, m.top, m.right, m.bottom)
    }
    val picker = remember { FaceSourcePicker() }
    // The analyzer's face is one FaceLocator has seen; the camera alone also reports lamps and doorways.
    val confirmation = remember { FaceConfirmation() }

    LaunchedEffect(gestureFlow, viewSize) {
        if (viewSize == IntSize.Zero) return@LaunchedEffect
        var lastTime = -1L
        gestureFlow.collect { st ->
            if (!st.analyzing) {
                hands.clear(); faces.clear(); picker.reset(); confirmation.clear(); lastTime = -1L
                return@collect
            }
            if (st.timeNs == lastTime) return@collect // only isTimerPending changed
            lastTime = st.timeNs
            hands.submit(listOfNotNull(st.handBox?.let { toView(it, st) }), st.timeNs)
            val face = st.faceBox?.takeIf { faceOn.value }
            confirmation.confirm(listOfNotNull(face?.let { toView(it, st) }?.let { NormRect(it[0], it[1], it[2], it[3]) }), st.timeNs)
            if (picker.onAnalyzer(face != null, st.timeNs)) {
                faces.submit(listOfNotNull(face?.let { toView(it, st) }), st.timeNs)
            }
        }
    }
    // The camera's own faces, every preview frame, while the palm timer runs and the camera
    // reports any (FaceSourcePicker).
    LaunchedEffect(sensorFacesFlow, viewSize) {
        if (sensorFacesFlow == null || viewSize == IntSize.Zero) return@LaunchedEffect
        sensorFacesFlow.collect { sf ->
            latestSensor[0] = sf
            val g = sf.geometry ?: return@collect
            if (!sf.supported || !gestureFlow.value.analyzing || g.front != front.value) return@collect
            // The palm timer ties the hand to one person: the largest face.
            val w = viewSize.width.toFloat()
            val h = viewSize.height.toFloat()
            // The camera's rectangle is tight (eyes to mouth): bracket the whole face.
            val drawn = sf.faces.map { FaceBoxShape.drawnFace(ViewfinderMapping.cropToView(it, g, w, h, zoom.value()), w, h, up.value()) }
            val main = confirmation.filter(drawn, sf.timeNs).firstOrNull()?.takeIf { faceOn.value }
            if (!picker.onSensor(main != null, sf.timeNs)) return@collect
            faces.submit(listOfNotNull(main?.let { floatArrayOf(it.left, it.top, it.right, it.bottom) }), sf.timeNs)
        }
    }

    val pulse = if (pending) {
        rememberInfiniteTransition(label = "handLockPulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(420, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "handLockPulseValue",
        )
    } else null
    Box(Modifier.fillMaxSize().onSizeChanged { viewSize = it }) {
        TrackedBoxesCanvas(faces, roleOf = { BracketRole.FACE }, modifier = Modifier.fillMaxSize())
        TrackedBoxesCanvas(
            hands,
            roleOf = { if (pending) BracketRole.HAND_LOCKED else BracketRole.HAND },
            modifier = Modifier.fillMaxSize(),
            pulse = { pulse?.value ?: 0f },
        )
    }
}

/** A hand may be missed for a few analyzed frames while it is held up (PalmTriggerPolicy allows gaps). */
private const val HAND_HOLD_NS = 450_000_000L
private const val FACE_HOLD_NS = 350_000_000L

@Composable
fun CameraGrid(mode: GridMode) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val strokeWidth = 1.dp.toPx()
        val color = Color.White.copy(alpha = 0.3f)
        val shadowColor = Color.Black.copy(alpha = 0.2f)

        fun drawGridLine(start: Offset, end: Offset) {
            drawLine(shadowColor, start + Offset(1f, 1f), end + Offset(1f, 1f), strokeWidth)
            drawLine(color, start, end, strokeWidth)
        }

        when (mode) {
            GridMode.GRID_3X3 -> {
                // Vertical
                drawGridLine(Offset(size.width / 3, 0f), Offset(size.width / 3, size.height))
                drawGridLine(Offset(2 * size.width / 3, 0f), Offset(2 * size.width / 3, size.height))
                // Horizontal
                drawGridLine(Offset(0f, size.height / 3), Offset(size.width, size.height / 3))
                drawGridLine(Offset(0f, 2 * size.height / 3), Offset(size.width, 2 * size.height / 3))
            }
            GridMode.GRID_4X4 -> {
                for (i in 1..3) {
                    drawGridLine(Offset(i * size.width / 4, 0f), Offset(i * size.width / 4, size.height))
                    drawGridLine(Offset(0f, i * size.height / 4), Offset(size.width, i * size.height / 4))
                }
            }
            GridMode.GOLDEN_RATIO -> {
                val ratio = 0.618f
                val invRatio = 1f - ratio
                // Vertical
                drawGridLine(Offset(size.width * invRatio, 0f), Offset(size.width * invRatio, size.height))
                drawGridLine(Offset(size.width * ratio, 0f), Offset(size.width * ratio, size.height))
                // Horizontal
                drawGridLine(Offset(0f, size.height * invRatio), Offset(size.width, size.height * invRatio))
                drawGridLine(Offset(0f, size.height * ratio), Offset(size.width, size.height * ratio))
            }
            else -> {}
        }
    }
}

@Composable
private fun LevelerFade(visible: Boolean, content: @Composable () -> Unit) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(200), label = "levelerFade")
    if (alpha > 0f) {
        Box(Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }) { content() }
    }
}

/** Within this many degrees the levelers snap and turn [LevelColor]. */
private const val LEVEL_TOLERANCE_DEG = 1f

/** Amber "you are level" color of both levelers. */
private val LevelColor = Color(0xFFFFC107)

/**
 * Landscape horizon: fixed side marks for the frame and a center line that stays parallel to
 * the real horizon. When level, the line snaps straight and everything turns amber.
 * [roll] is the device roll (+-90 in landscape); it is read during drawing only.
 */
@Composable
fun HorizonLeveler(roll: () -> Float) {
    val accent = LevelColor
    Canvas(modifier = Modifier.fillMaxSize()) {
        val tilt = roll()
        val center = Offset(size.width / 2, size.height / 2)
        val half = 48.dp.toPx()
        val gap = 10.dp.toPx()
        val mark = 24.dp.toPx()

        // Nearest landscape/portrait frame, then the remaining tilt within it.
        val frameRotation = when {
            tilt > -45f && tilt <= 45f -> 0f
            tilt > 45f && tilt <= 135f -> 90f
            tilt > 135f || tilt <= -135f -> 180f
            else -> -90f
        }
        val relative = tilt - frameRotation
        val isLevel = abs(relative) < LEVEL_TOLERANCE_DEG
        val color = if (isLevel) accent else Color.White
        val shadow = Color.Black.copy(alpha = 0.35f)
        val stroke = 2.dp.toPx()
        val shadowOffset = Offset(0f, 1.dp.toPx())

        fun line(start: Offset, end: Offset, c: Color) {
            drawLine(shadow, start + shadowOffset, end + shadowOffset, stroke, cap = StrokeCap.Round)
            drawLine(c, start, end, stroke, cap = StrokeCap.Round)
        }

        rotate(degrees = -frameRotation, pivot = center) {
            // Fixed marks show where "level" is for the photo frame.
            val markColor = if (isLevel) accent else Color.White.copy(alpha = 0.7f)
            line(Offset(center.x - half - gap - mark, center.y), Offset(center.x - half - gap, center.y), markColor)
            line(Offset(center.x + half + gap, center.y), Offset(center.x + half + gap + mark, center.y), markColor)
            // The center line follows the real horizon.
            rotate(degrees = if (isLevel) 0f else -relative, pivot = center) {
                line(Offset(center.x - half, center.y), Offset(center.x + half, center.y), color)
            }
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(name = "Levelers", widthDp = 240, heightDp = 880)
@Composable
private fun LevelersPreview() {
    com.fearmikey.camera.ui.theme.ViewfinderTheme {
        val background = Modifier.background(Color(0xFF556B55))
        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
            // Landscape, 4 degrees off / level.
            Box(Modifier.weight(1f).fillMaxSize().then(background)) { HorizonLeveler(roll = { -86f }) }
            Box(Modifier.weight(1f).fillMaxSize().then(background)) { HorizonLeveler(roll = { -90.4f }) }
            // Pointing down, tilted / level.
            Box(Modifier.weight(1f).fillMaxSize().then(background)) { TopDownLeveler(tilt = { Offset(6f, -3f) }) }
            Box(Modifier.weight(1f).fillMaxSize().then(background)) { TopDownLeveler(tilt = { Offset(0.3f, 0.2f) }) }
        }
    }
}

/**
 * Top-down bubble level: a fixed target circle in the center and a dot that drifts toward the
 * raised edge. Level the phone to bring the dot into the circle; within
 * [LEVEL_TOLERANCE_DEG] it snaps to the center and both turn amber.
 * [tilt] is degrees away from straight down (x: right edge raised, y: top edge raised).
 */
@Composable
fun TopDownLeveler(tilt: () -> Offset) {
    val accent = LevelColor
    Canvas(modifier = Modifier.fillMaxSize()) {
        val t = tilt()
        val center = Offset(size.width / 2, size.height / 2)
        val isLevel = t.getDistance() < LEVEL_TOLERANCE_DEG
        val color = if (isLevel) accent else Color.White
        val shadow = Color.Black.copy(alpha = 0.35f)
        val ringRadius = 22.dp.toPx()
        val dotRadius = 6.dp.toPx()
        val shadowOffset = Offset(0f, 1.dp.toPx())

        // 4dp per degree, kept inside a 20-degree radius (the leveler hides past 30).
        val perDegree = 4.dp.toPx()
        val maxOffset = 20f * perDegree
        var offset = Offset(t.x * perDegree, -t.y * perDegree)
        val distance = offset.getDistance()
        if (distance > maxOffset) offset *= maxOffset / distance
        if (isLevel) offset = Offset.Zero

        val ringStroke = Stroke(width = 2.dp.toPx())
        drawCircle(shadow, ringRadius, center + shadowOffset, style = ringStroke)
        drawCircle(color, ringRadius, center, style = ringStroke)
        if (isLevel) drawCircle(accent.copy(alpha = 0.25f), ringRadius, center)

        val dotCenter = center + offset
        drawCircle(shadow, dotRadius, dotCenter + shadowOffset)
        drawCircle(color, dotRadius, dotCenter)
    }
}

/** A new focus spot closes in from this much larger, like a lens settling. */
private const val FOCUS_ENTRY_SCALE = 1.35f

/**
 * Where a tap or long-press holds focus. Full size while [FocusState.isExpanded]: white and
 * pulsing during the scan, accent once sharp, plain white when nothing sharp was found (the
 * spot is then only metered). Afterwards a small marker stays for as long as the hold lasts,
 * so it is visible that focus is not following the scene; a long-press lock keeps a larger
 * double ring (its "AE/AF lock" chip is drawn by CameraPreview).
 */
@Composable
fun FocusRing(state: FocusState) {
    // Only the scan pulses: a hold's marker can stay for minutes and must not keep animating.
    val pulse = if (state.status == FocusStatus.SCANNING) {
        rememberInfiniteTransition(label = "focusPulse").animateFloat(
            initialValue = 1.0f,
            targetValue = 0.4f,
            animationSpec = infiniteRepeatable(
                animation = tween(600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "focusPulseOpacity"
        )
    } else null

    val entry = remember { Animatable(FOCUS_ENTRY_SCALE) }
    LaunchedEffect(state.point) {
        entry.snapTo(FOCUS_ENTRY_SCALE)
        entry.animateTo(1f, tween(220, easing = FastOutSlowInEasing))
    }
    val radius = animateDpAsState(
        targetValue = when {
            state.isExpanded -> 40.dp
            state.isPinned -> 30.dp
            else -> 14.dp
        },
        animationSpec = tween(250, easing = FastOutSlowInEasing),
        label = "focusRadius"
    )
    val restAlpha = animateFloatAsState(
        targetValue = if (state.isExpanded || state.isPinned) 1f else 0.75f,
        animationSpec = tween(250),
        label = "focusAlpha"
    )

    val accent = CameraAccent
    // All animated values are read while drawing, so they redraw without recomposing the HUD.
    Canvas(modifier = Modifier.fillMaxSize()) {
        val color = if (state.status == FocusStatus.FOCUSED) accent else Color.White
        val alpha = (pulse?.value ?: 1f) * restAlpha.value
        val center = Offset(state.point.x * size.width, state.point.y * size.height)
        val radiusPx = radius.value.toPx() * entry.value
        val stroke = Stroke(width = 2.dp.toPx())

        // Thin shadow keeps the ring readable on bright scenes.
        drawCircle(Color.Black.copy(alpha = 0.3f * alpha), radiusPx, center + Offset(0f, 1.dp.toPx()), style = stroke)
        drawCircle(color.copy(alpha = alpha), radiusPx, center, style = stroke)
        if (state.isExpanded || state.isPinned) {
            // Subtle inner circle
            drawCircle(
                color = color.copy(alpha = alpha * 0.5f),
                radius = radiusPx * 0.8f,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(name = "Focus ring states", widthDp = 240, heightDp = 480)
@Composable
private fun FocusRingPreview() {
    com.fearmikey.camera.ui.theme.ViewfinderTheme {
        Box(Modifier.fillMaxSize().background(Color(0xFF556B55))) {
            FocusRing(FocusState(Offset(0.3f, 0.15f)))
            FocusRing(FocusState(Offset(0.7f, 0.15f), FocusStatus.FOCUSED))
            FocusRing(FocusState(Offset(0.3f, 0.45f), FocusStatus.FAILED))
            FocusRing(FocusState(Offset(0.7f, 0.45f), FocusStatus.FOCUSED, isExpanded = false))
            FocusRing(FocusState(Offset(0.3f, 0.75f), FocusStatus.FOCUSED, isPinned = true, isExpanded = false))
            FocusRing(FocusState(Offset(0.7f, 0.75f), FocusStatus.FAILED, isExpanded = false))
        }
    }
}
