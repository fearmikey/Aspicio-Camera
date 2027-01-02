package com.fearmikey.camera.ui.camera

import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathData
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.R
import com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame
import com.fearmikey.camera.data.engine.analysis.SensorFaces
import com.fearmikey.camera.domain.model.FaceBoxShape
import com.fearmikey.camera.domain.model.FaceConfirmation
import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.FaceSourcePicker
import com.fearmikey.camera.domain.model.TrackedBox
import com.fearmikey.camera.domain.model.ViewfinderMapping
import com.fearmikey.camera.domain.model.PortraitAperture
import com.fearmikey.camera.ui.theme.ViewfinderTheme
import com.fearmikey.camera.ui.util.apertureText
import com.fearmikey.camera.ui.util.currentResources
import com.fearmikey.camera.ui.util.text
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Portrait mode viewfinder overlay: a live preview of the background blur (the analyzer's
 * low-resolution blurred background, drawn over the sharp camera preview wherever it is not a
 * person; it fades out while the picture moves, because it is always a moment behind, and
 * back in once things are still), brackets around the faces that will be kept sharp, and a
 * framing hint. Everything
 * is mapped from the analysis frame onto [previewView] with CameraX's CoordinateTransform.
 * Must be laid out with the same bounds as [previewView].
 */
@androidx.annotation.OptIn(TransformExperimental::class)
@Composable
fun PortraitFaceOverlay(
    frameFlow: StateFlow<PortraitFaceFrame>,
    previewView: PreviewView?,
    modifier: Modifier = Modifier,
    /** The camera's own face detection: when the camera has it, its faces (every preview frame) are drawn. */
    sensorFacesFlow: StateFlow<SensorFaces>? = null,
    /** Which way is up for people on screen (CameraViewModel.orientationState), for camera face boxes. */
    faceUp: () -> Int = { 0 },
) {
    val frame by frameFlow.collectAsState()
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val cache = remember { TransformCache() }
    val tracker = rememberBoxTrackerState(factory = { TrackedBox(holdNs = PORTRAIT_FACE_HOLD_NS) })
    val picker = remember { FaceSourcePicker() }
    // Only faces the analyzer has seen too: the camera alone also reports lamps and doorways.
    // Twice, because the analyzer takes a steering wheel for a face in a single frame now and then.
    val confirmation = remember { FaceConfirmation(hits = 2) }
    // Updated only when it changes, so the camera's 30 results a second don't recompose this.
    var sensorHasFaces by remember { mutableStateOf(false) }

    // The camera's own faces, every preview frame, while it reports any (FaceSourcePicker).
    LaunchedEffect(sensorFacesFlow, viewSize) {
        if (sensorFacesFlow == null || viewSize == IntSize.Zero) return@LaunchedEffect
        sensorFacesFlow.collect { sf ->
            val g = sf.geometry
            if (!sf.supported || g == null) return@collect
            val w = viewSize.width.toFloat()
            val h = viewSize.height.toFloat()
            // The camera's rectangle is tight (eyes to mouth): bracket the whole face.
            val faces = confirmation.filter(sf.faces.map { FaceBoxShape.drawnFace(ViewfinderMapping.cropToView(it, g, w, h), w, h, faceUp()) }, sf.timeNs)
            sensorHasFaces = faces.isNotEmpty()
            if (!picker.onSensor(faces.isNotEmpty(), sf.timeNs)) return@collect
            tracker.submit(faces.map { floatArrayOf(it.left, it.top, it.right, it.bottom) }, sf.timeNs)
        }
    }
    // The analyzer's faces (about 10 a second) otherwise. Mapped with CameraX's
    // CoordinateTransform and handed to the tracker once per face detection (the blur overlays
    // in between repeat the same faces).
    LaunchedEffect(frameFlow, previewView, viewSize) {
        var lastTime = -1L
        frameFlow.collect { f ->
            if (f.facesTimeNs == lastTime) return@collect
            val transform = cache.get(f.transform, previewView, viewSize) ?: return@collect
            lastTime = f.facesTimeNs
            val time = if (f.facesTimeNs != 0L) f.facesTimeNs else System.nanoTime()
            val w = viewSize.width.toFloat()
            val h = viewSize.height.toFloat()
            val boxes = f.faces.map { r ->
                val pts = floatArrayOf(
                    r.left * f.frameWidth, r.top * f.frameHeight,
                    r.right * f.frameWidth, r.bottom * f.frameHeight,
                )
                transform.mapPoints(pts)
                // Mirroring (front camera) can swap the corners.
                floatArrayOf(minOf(pts[0], pts[2]) / w, minOf(pts[1], pts[3]) / h, maxOf(pts[0], pts[2]) / w, maxOf(pts[1], pts[3]) / h)
            }
            val found = boxes.map { NormRect(it[0], it[1], it[2], it[3]) }
            confirmation.confirm(found, time)
            val seen = confirmation.filter(found, time)
            if (picker.onAnalyzer(seen.isNotEmpty(), time)) {
                tracker.submit(seen.map { floatArrayOf(it.left, it.top, it.right, it.bottom) }, time)
            }
        }
    }

    // Blur overlay bitmap -> view pixels (it covers the whole analysis frame).
    val blur = frame.backgroundBlur
    val blurMatrix = remember(frame, previewView, viewSize) {
        val bitmap = frame.backgroundBlur ?: return@remember null
        val transform = cache.get(frame.transform, previewView, viewSize) ?: return@remember null
        android.graphics.Matrix().also { m ->
            transform.transform(m)
            m.preScale(frame.frameWidth / bitmap.width.toFloat(), frame.frameHeight / bitmap.height.toFloat())
        }
    }
    val blurPaint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG) }
    // Out quickly (the overlay is in the wrong place by now) but with a short soft tail, so a
    // movement doesn't read as the focus jumping (issue #6); back in as a gentle ease once
    // the picture has settled, so it does not pop in. The owner tried a faster fade-in (300 ms,
    // easing out only) and preferred this one.
    val blurAlpha by animateFloatAsState(
        targetValue = if (frame.blurVisible) 1f else 0f,
        animationSpec = if (frame.blurVisible) {
            tween(durationMillis = 400, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 250, easing = LinearOutSlowInEasing)
        },
        label = "portraitBlurAlpha"
    )

    // A face is "missing" only after a short grace period, so the hint doesn't flicker.
    val hasFaces = frame.faces.isNotEmpty() || sensorHasFaces
    var noFace by remember { mutableStateOf(false) }
    LaunchedEffect(hasFaces) {
        noFace = false
        if (!hasFaces) {
            delay(1500.milliseconds)
            noFace = true
        }
    }
    // The head box's short side against the frame's short side, so it reads the same when
    // the phone (and with it the box in this frame) is turned sideways.
    val tooFar = frame.faces.firstOrNull()?.let { f ->
        minOf(f.width() * frame.frameWidth, f.height() * frame.frameHeight) <
            MIN_FACE_WIDTH * minOf(frame.frameWidth, frame.frameHeight)
    } == true
    val hint = when {
        noFace -> stringResource(R.string.portrait_no_face)
        tooFar -> stringResource(R.string.portrait_too_far)
        else -> null
    }

    Box(modifier.onSizeChanged { viewSize = it }) {
        if (blur != null && blurMatrix != null) {
            // The analysis frame can be taller than the viewfinder (16:9, full screen): clip.
            Canvas(Modifier.fillMaxSize().clipToBounds()) {
                val alpha = (blurAlpha * 255f).toInt().coerceIn(0, 255)
                if (alpha == 0) return@Canvas
                blurPaint.alpha = alpha
                drawIntoCanvas { it.nativeCanvas.drawBitmap(blur, blurMatrix, blurPaint) }
            }
        }
        PortraitFaceGuide(tracker = tracker, hint = hint, modifier = Modifier.fillMaxSize())
    }
}

/** Preview/test entry: [faces] in pixels of a [width] x [height] canvas, shown at once. */
@Composable
fun PortraitFaceGuide(
    faces: List<Rect>,
    hint: String?,
    modifier: Modifier = Modifier,
    width: Float = 1080f,
    height: Float = 1440f,
) {
    val tracker = rememberBoxTrackerState(factory = { TrackedBox(fadeInNs = 0L) })
    LaunchedEffect(faces) {
        tracker.submit(faces.map { floatArrayOf(it.left / width, it.top / height, it.right / width, it.bottom / height) }, System.nanoTime())
    }
    PortraitFaceGuide(tracker, hint, modifier)
}

/**
 * Draws the face brackets (moved every display frame by [tracker]: the main subject, which is
 * kept sharp, in the accent color, other people in a dimmer white) and the hint pill.
 */
@Composable
fun PortraitFaceGuide(
    tracker: BoxTrackerState,
    hint: String?,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        TrackedBoxesCanvas(
            tracker,
            roleOf = { if (it.rank == 0) BracketRole.SUBJECT else BracketRole.FACE_SECONDARY },
            modifier = Modifier.fillMaxSize(),
        )
        AnimatedVisibility(
            visible = hint != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 16.dp)
        ) {
            // Keep the last text (plain holder, not state) so it doesn't vanish mid-fade.
            val lastHint = remember { arrayOf("") }
            if (hint != null) lastHint[0] = hint
            Text(
                text = lastHint[0],
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }
    }
}

/** A face missed for a moment (turned aside, a detection skipped) keeps its brackets this long. */
private const val PORTRAIT_FACE_HOLD_NS = 350_000_000L

/** Faces narrower than this (fraction of the frame) get too little separation. */
private const val MIN_FACE_WIDTH = 0.1f

/**
 * Simulated-aperture control for Portrait mode: a compact "ƒ/2.8" pill that expands into a
 * slider (right = more blur). Collapses again after a few idle seconds.
 */
@Composable
fun PortraitApertureControl(
    aperture: Float,
    onApertureChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val haptic = LocalHapticFeedback.current
    val stops = PortraitAperture.stops
    // Slider position 0 = least blur (largest f-number).
    val position = stops.size - 1 - stops.indexOf(PortraitAperture.nearest(aperture))
    val shown = apertureText(aperture).text()
    val resources = currentResources()

    LaunchedEffect(expanded, aperture) {
        if (expanded && !initiallyExpanded) {
            delay(4.seconds)
            expanded = false
        }
    }

    Surface(
        color = Color.Black.copy(alpha = 0.5f),
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.animateContentSize()
    ) {
        if (!expanded) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clickable { expanded = true }
                    .semantics { contentDescription = resources.getString(R.string.background_blur_value, shown) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.Camera, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    shown,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(296.dp).padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { expanded = false }
                ) {
                    Icon(Icons.Default.Camera, contentDescription = null, tint = CameraAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.blur_value, shown),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                Slider(
                    value = position.toFloat(),
                    onValueChange = { v ->
                        val index = stops.size - 1 - v.toInt().coerceIn(0, stops.size - 1)
                        val f = stops[index]
                        if (f != PortraitAperture.nearest(aperture)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onApertureChange(f)
                        }
                    },
                    valueRange = 0f..(stops.size - 1).toFloat(),
                    steps = stops.size - 2,
                    colors = SliderDefaults.colors(
                        thumbColor = CameraAccent,
                        activeTrackColor = CameraAccent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        activeTickColor = OnCameraAccent.copy(alpha = 0.6f),
                        inactiveTickColor = Color.White.copy(alpha = 0.5f),
                    ),
                    modifier = Modifier.semantics { contentDescription = resources.getString(R.string.background_blur) }
                )
                Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(apertureText(stops.last()).text(), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.weight(1f))
                    Text(apertureText(stops.first()).text(), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/**
 * Portrait's shutter icon: a person in front of a hatched background (the part that gets
 * blurred). 24dp viewport; the hatching is clipped to a rounded rectangle that leaves a gap
 * around the head and above the shoulders. One color, so it takes any tint.
 */
val PortraitShutterGlyph: ImageVector by lazy {
    val ink = SolidColor(Color.Black)
    ImageVector.Builder(
        name = "PortraitShutterGlyph",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        group(
            // One outline (no holes): top corners rounded, the bottom edge follows the
            // shoulders and loops over the head.
            clipPathData = PathData {
                moveTo(4.5f, 3.5f)
                horizontalLineTo(19.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 21f, 5f)
                verticalLineTo(18.2f)
                curveTo(21f, 16.4f, 17.6f, 15.1f, 14.9f, 14.6f)
                verticalLineTo(13.26f)
                arcTo(3.8f, 3.8f, 0f, true, false, 9.1f, 13.26f)
                verticalLineTo(14.6f)
                curveTo(6.4f, 15.1f, 3f, 16.4f, 3f, 18.2f)
                verticalLineTo(5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 4.5f, 3.5f)
                close()
            }
        ) {
            // 45° stripes, one every 3.6 units across.
            path(stroke = ink, strokeLineWidth = 1.3f) {
                repeat(10) { i ->
                    val c = 7.2f + 3.6f * i
                    moveTo(c - 20f, 20f)
                    lineTo(c - 2f, 2f)
                }
            }
        }
        // Head.
        path(fill = ink) {
            moveTo(14.7f, 10.8f)
            arcTo(2.7f, 2.7f, 0f, true, true, 9.3f, 10.8f)
            arcTo(2.7f, 2.7f, 0f, true, true, 14.7f, 10.8f)
            close()
        }
        // Shoulders.
        path(fill = ink) {
            moveTo(3.5f, 21f)
            verticalLineTo(19.9f)
            curveTo(3.5f, 17.1f, 9.2f, 15.6f, 12f, 15.6f)
            reflectiveCurveTo(20.5f, 17.1f, 20.5f, 19.9f)
            verticalLineTo(21f)
            close()
        }
    }.build()
}

@Preview(name = "Portrait shutter glyph", backgroundColor = 0xFF000000, showBackground = true)
@Composable
private fun PortraitShutterGlyphPreview() {
    Row(
        Modifier.padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // As on the shutter (72dp white disc), and enlarged to check the outline.
        Box(Modifier.size(72.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
            Icon(PortraitShutterGlyph, contentDescription = null, tint = Color.Black, modifier = Modifier.size(24.dp))
        }
        Box(Modifier.size(144.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
            Icon(PortraitShutterGlyph, contentDescription = null, tint = Color.Black, modifier = Modifier.size(96.dp))
        }
    }
}

@Preview(name = "Portrait guide", widthDp = 360, heightDp = 480, backgroundColor = 0xFF3A4A5A, showBackground = true)
@Composable
private fun PortraitFaceGuidePreview() {
    ViewfinderTheme {
        PortraitFaceGuide(
            faces = listOf(Rect(Offset(330f, 260f), Offset(620f, 640f)), Rect(Offset(700f, 380f), Offset(860f, 590f))),
            hint = null,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Preview(name = "Portrait hint", widthDp = 360, heightDp = 200, backgroundColor = 0xFF3A4A5A, showBackground = true)
@Composable
private fun PortraitHintPreview() {
    ViewfinderTheme {
        PortraitFaceGuide(faces = emptyList(), hint = stringResource(R.string.portrait_no_face), modifier = Modifier.fillMaxSize())
    }
}

@Preview(name = "Aperture control", backgroundColor = 0xFF000000, showBackground = true)
@Composable
private fun PortraitApertureControlPreview() {
    ViewfinderTheme {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PortraitApertureControl(aperture = 2.8f, onApertureChange = {})
            Spacer(Modifier.size(16.dp))
            PortraitApertureControl(aperture = 1.8f, onApertureChange = {}, initiallyExpanded = true)
        }
    }
}
