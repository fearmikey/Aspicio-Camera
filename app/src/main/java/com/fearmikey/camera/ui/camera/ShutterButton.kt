package com.fearmikey.camera.ui.camera

import com.fearmikey.camera.ui.util.clockText
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.Timelapse
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.ShutterSlide
import com.fearmikey.camera.domain.model.SoundWarning
import com.fearmikey.camera.ui.util.messageRes
import com.fearmikey.camera.ui.util.numberText
import kotlinx.coroutines.launch

/** Record red used by the video shutter and the recording indicator. */
val RecordRed = Color(0xFFF2382F)

/**
 * SLOW_MOTION / TIME_LAPSE: a smaller white disc with the mode's glyph on a filled dark circle;
 * recording turns it into the red stop square like VIDEO.
 */
enum class ShutterStyle {
    PHOTO, VIDEO, PANORAMA, SLOW_MOTION, TIME_LAPSE;

    val records: Boolean get() = this == VIDEO || this == SLOW_MOTION || this == TIME_LAPSE
    val hasGlyphDisc: Boolean get() = this == SLOW_MOTION || this == TIME_LAPSE
}

/** Outer size of [ShutterButton]; constant in every state so the controls never shift. */
val ShutterSize = 88.dp

private val RingWidth = 7.dp
/** Dark ring around the disc (white on the progress arc and the capture pulse). */
private val RingColor = Color(0xFF3A3A3C)
private val DiscSize = 72.dp
/** White disc of the SLOW_MOTION / TIME_LAPSE styles, on a filled [RingColor] circle. */
private val GlyphDiscSize = 56.dp
private val StopSize = 30.dp
private val PanoramaStopSize = 36.dp
/** White stop square of a capture that can be finished early (Night). */
private val CaptureStopSize = 38.dp
/** Hold time before a press becomes QuickTake / hold-to-record (taps are well under this). */
private const val LONG_PRESS_MS = 300L

/**
 * The capture button. Everything is drawn in one Canvas so the inner shape can morph:
 * photo = white disc in a dark ring, video = red disc in the ring, recording = small red
 * rounded square (stop) in the ring, panorama sweep = dark disc with a white stop square.
 * Pressing shrinks the inner shape (springs back on release); a photo tap also sends a short
 * ring pulse outwards. [progress] (0..1, null = none) turns the ring into a progress arc for
 * multi-frame captures. [stopCapture] (a Night capture that a tap finishes early) shows a white
 * stop square in a white ring, and so does [timerRunning] (a tap cancels the self-timer).
 * The footprint is always [ShutterSize], whatever the state.
 *
 * A tap calls [onCapture]; holding for [LONG_PRESS_MS] calls [onLongPressStart] and [onLongPressEnd] on
 * release (QuickTake / hold to record). A null [onLongPressStart] makes a hold act as a tap.
 * With [onBurstStart], sliding to the left before that calls it instead, and [onBurstEnd] on release,
 * wherever the finger is by then.
 */
@Composable
fun ShutterButton(
    style: ShutterStyle,
    isRecording: Boolean,
    isPanoramaCapturing: Boolean,
    onCapture: () -> Unit,
    modifier: Modifier = Modifier,
    progress: Float? = null,
    stopCapture: Boolean = false,
    /**
     * With [stopCapture]: how far the capture is (0..1), drawn as an arc filling the ring. A
     * lambda read while drawing, so a per-frame countdown redraws only the ring.
     */
    stopProgress: (() -> Float)? = null,
    /** The self-timer counts down: the same stop square, and a tap or a hold cancels it. */
    timerRunning: Boolean = false,
    onLongPressStart: (() -> Unit)? = null,
    onLongPressEnd: () -> Unit = {},
    onBurstStart: (() -> Unit)? = null,
    onBurstEnd: () -> Unit = {},
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val latestCapture by rememberUpdatedState(onCapture)
    // While the timer runs there is nothing to hold or slide for: a hold is a tap, sliding off does nothing.
    val latestLongStart by rememberUpdatedState(onLongPressStart.takeUnless { timerRunning })
    val latestLongEnd by rememberUpdatedState(onLongPressEnd)
    val latestBurstStart by rememberUpdatedState(onBurstStart.takeUnless { timerRunning })
    val latestBurstEnd by rememberUpdatedState(onBurstEnd)
    val latestStyle by rememberUpdatedState(style)
    val latestRecording by rememberUpdatedState(isRecording)
    val latestTimer by rememberUpdatedState(timerRunning)

    var pressed by remember { mutableStateOf(false) }
    val pulse = remember { Animatable(1f) }

    val whiteStop = stopCapture || timerRunning
    val stop = isRecording || isPanoramaCapturing || whiteStop
    val morphSpring = spring<androidx.compose.ui.unit.Dp>(dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow)
    // A Night capture's stop square is there at once: letting go of the camera holds up the main thread
    // right after the first frame, and the animation with it.
    val innerSize by animateDpAsState(
        when {
            isPanoramaCapturing -> PanoramaStopSize
            isRecording -> StopSize
            whiteStop -> CaptureStopSize
            style.hasGlyphDisc -> GlyphDiscSize
            else -> DiscSize
        },
        if (stopCapture) snap() else morphSpring, label = "shutterInnerSize"
    )
    val squareness by animateFloatAsState(
        if (stop) 1f else 0f,
        if (stopCapture) snap() else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "shutterSquareness"
    )
    val innerColor by animateColorAsState(
        when {
            isPanoramaCapturing -> Color.White
            isRecording || style == ShutterStyle.VIDEO -> RecordRed
            else -> Color.White
        },
        tween(240), label = "shutterColor"
    )
    val ringColor by animateColorAsState(if (whiteStop) Color.White else RingColor, tween(200), label = "shutterRingColor")
    // Panorama sweep: the ring gives way to a translucent disc behind the stop square.
    val ringAlpha by animateFloatAsState(if (isPanoramaCapturing) 0f else 1f, tween(220), label = "shutterRing")
    val pressScale by animateFloatAsState(
        if (pressed) 0.86f else 1f,
        if (pressed) spring(stiffness = Spring.StiffnessHigh)
        else spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium),
        label = "shutterPress"
    )
    // After a Night capture's countdown the ring is full: go on from there, not from an empty one.
    val progressAnim by animateFloatAsState(
        progress ?: if (stopCapture) 1f else 0f, spring(stiffness = Spring.StiffnessLow), label = "shutterProgress"
    )
    val busy = progress != null
    val innerAlpha by animateFloatAsState(if (busy) 0.45f else 1f, tween(200), label = "shutterBusy")
    val glyphAlpha by animateFloatAsState(
        if (style == ShutterStyle.PANORAMA && !isPanoramaCapturing) 1f else 0f, tween(180), label = "panoGlyph"
    )
    // Slow motion / time lapse: filled dark circle behind the disc, mode glyph on the disc.
    val discFill by animateFloatAsState(if (style.hasGlyphDisc) 1f else 0f, tween(200), label = "shutterDiscFill")
    val modeGlyphAlpha by animateFloatAsState(
        if (style.hasGlyphDisc && !isRecording) 1f else 0f, tween(160), label = "modeGlyph"
    )

    val description = when {
        isPanoramaCapturing -> stringResource(R.string.stop_panorama)
        isRecording -> stringResource(R.string.stop_recording)
        stopCapture -> stringResource(R.string.finish_photo_now)
        timerRunning -> stringResource(R.string.cancel_timer)
        style.records -> stringResource(R.string.start_recording)
        style == ShutterStyle.PANORAMA -> stringResource(R.string.start_panorama)
        else -> stringResource(R.string.take_photo)
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(ShutterSize)
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick { latestCapture(); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressed = true
                    var timedOut = true
                    var up: PointerInputChange? = null
                    val burstStart = latestBurstStart
                    if (burstStart == null) {
                        up = withTimeoutOrNull(LONG_PRESS_MS) {
                            waitForUpOrCancellation().also { timedOut = false }
                        }
                    } else {
                        when (val end = awaitSlide(down)) {
                            SlideEnd.Burst -> {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                burstStart()
                                // Also when the gesture is taken away: the burst must never go on by itself.
                                try {
                                    awaitRelease(down)
                                } finally {
                                    pressed = false
                                    latestBurstEnd()
                                }
                                return@awaitEachGesture
                            }
                            SlideEnd.Hold -> Unit
                            is SlideEnd.Up -> {
                                timedOut = false
                                up = end.change
                            }
                        }
                    }
                    val longStart = latestLongStart
                    when {
                        timedOut && longStart != null -> {
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            longStart()
                            waitForUpOrCancellation()
                            pressed = false
                            latestLongEnd()
                        }
                        timedOut -> {
                            // No hold action: a long tap is still a tap if it ends on the button.
                            val late = waitForUpOrCancellation()
                            pressed = false
                            if (late != null) latestCapture()
                        }
                        up != null -> {
                            pressed = false
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            if (latestStyle == ShutterStyle.PHOTO && !latestRecording && !latestTimer) {
                                scope.launch {
                                    pulse.snapTo(0f)
                                    pulse.animateTo(1f, tween(420, easing = LinearOutSlowInEasing))
                                }
                            }
                            latestCapture()
                        }
                        else -> pressed = false // canceled (e.g. turned into a swipe)
                    }
                }
            }
    ) {
        Canvas(Modifier.matchParentSize()) {
            val ringPx = RingWidth.toPx()
            val ringRadius = (size.minDimension - ringPx) / 2f

            // Capture pulse: a ring that expands past the button and fades out.
            val p = pulse.value
            if (p < 1f) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.45f * (1f - p)),
                    radius = ringRadius + p * 14.dp.toPx(),
                    style = Stroke(width = 4.dp.toPx() * (1f - p * 0.5f))
                )
            }

            if (isPanoramaCapturing || ringAlpha < 1f) {
                drawCircle(Color.White.copy(alpha = 0.16f * (1f - ringAlpha)))
            }
            if (discFill > 0f) {
                drawCircle(RingColor.copy(alpha = discFill * ringAlpha), radius = size.minDimension / 2f)
            }

            if (ringAlpha > 0f) {
                if (busy) {
                    drawCircle(
                        color = RingColor.copy(alpha = ringAlpha),
                        radius = ringRadius, style = Stroke(ringPx)
                    )
                    drawArc(
                        color = Color.White.copy(alpha = ringAlpha),
                        startAngle = -90f,
                        sweepAngle = progressAnim.coerceIn(0f, 1f) * 360f,
                        useCenter = false,
                        topLeft = Offset(center.x - ringRadius, center.y - ringRadius),
                        size = Size(ringRadius * 2f, ringRadius * 2f),
                        style = Stroke(ringPx, cap = StrokeCap.Round)
                    )
                } else if (stopCapture && stopProgress != null) {
                    // Night capture: the ring fills as the countdown runs (same clock as the dial).
                    drawCircle(
                        color = Color.White.copy(alpha = 0.35f * ringAlpha),
                        radius = ringRadius, style = Stroke(ringPx)
                    )
                    drawArc(
                        color = Color.White.copy(alpha = ringAlpha),
                        startAngle = -90f,
                        sweepAngle = stopProgress().coerceIn(0f, 1f) * 360f,
                        useCenter = false,
                        topLeft = Offset(center.x - ringRadius, center.y - ringRadius),
                        size = Size(ringRadius * 2f, ringRadius * 2f),
                        style = Stroke(ringPx, cap = StrokeCap.Round)
                    )
                } else {
                    drawCircle(
                        color = ringColor.copy(alpha = ringAlpha),
                        radius = ringRadius, style = Stroke(ringPx)
                    )
                }
            }

            val side = innerSize.toPx() * pressScale
            val corner = lerp(side / 2f, (if (isPanoramaCapturing || whiteStop) 10.dp else 8.dp).toPx(), squareness)
                .coerceIn(0f, side / 2f)
            drawRoundRect(
                color = innerColor.copy(alpha = innerColor.alpha * innerAlpha),
                topLeft = Offset(center.x - side / 2f, center.y - side / 2f),
                size = Size(side, side),
                cornerRadius = CornerRadius(corner, corner)
            )
        }
        if (glyphAlpha > 0f) {
            PanoramaShutterGlyph(Modifier.graphicsLayer {
                alpha = glyphAlpha
                scaleX = pressScale
                scaleY = pressScale
            })
        }
        if (modeGlyphAlpha > 0f) {
            Icon(
                if (style == ShutterStyle.TIME_LAPSE) Icons.Default.Timelapse else Icons.Default.SlowMotionVideo,
                contentDescription = null,
                tint = Color.Black,
                modifier = Modifier.size(28.dp).graphicsLayer {
                    alpha = modeGlyphAlpha
                    scaleX = pressScale
                    scaleY = pressScale
                }
            )
        }
    }
}

/** How a press that may become a burst went on. */
private sealed interface SlideEnd {
    data object Burst : SlideEnd
    data object Hold : SlideEnd
    /** Released; null when it ended off the button. */
    data class Up(val change: PointerInputChange?) : SlideEnd
}

/** Follows a press until [ShutterSlide] has decided or it ends. Time counts from now, not from the event's clock. */
private suspend fun AwaitPointerEventScope.awaitSlide(down: PointerInputChange): SlideEnd {
    val startMs = SystemClock.uptimeMillis()
    var offset = Offset.Zero
    while (true) {
        val heldMs = SystemClock.uptimeMillis() - startMs
        when (ShutterSlide.decide(offset.x / density, offset.y / density, heldMs, LONG_PRESS_MS)) {
            ShutterSlide.Press.BURST -> return SlideEnd.Burst
            ShutterSlide.Press.HOLD -> return SlideEnd.Hold
            ShutterSlide.Press.UNDECIDED -> Unit
        }
        // Wakes up at the hold time, and at its extension, also when the finger rests.
        val untilMs = if (heldMs < LONG_PRESS_MS) LONG_PRESS_MS else LONG_PRESS_MS + ShutterSlide.LEANING_EXTRA_MS
        val event = withTimeoutOrNull(untilMs - heldMs) { awaitPointerEvent() } ?: continue
        val change = event.changes.firstOrNull { it.id == down.id } ?: return SlideEnd.Up(null)
        if (!change.pressed) {
            val onButton = change.position.x in 0f..size.width.toFloat() && change.position.y in 0f..size.height.toFloat()
            return SlideEnd.Up(change.takeIf { onButton && !it.isConsumed }).also { change.consume() }
        }
        offset = change.position - down.position
    }
}

private suspend fun AwaitPointerEventScope.awaitRelease(down: PointerInputChange) {
    while (true) {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
        if (event.changes.none { it.id == down.id && it.pressed }) return
    }
}

/** Number of photos the running burst has taken. */
@Composable
fun BurstCounterPill(count: Int, modifier: Modifier = Modifier) {
    Surface(color = Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(50), modifier = modifier) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.BurstMode, contentDescription = stringResource(R.string.burst), tint = Color.White, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = numberText(count),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * Recording time with a blinking red dot (pause icon and blinking time while paused).
 * Tabular digits keep the pill from changing width every second.
 */
@Composable
fun RecordingTimerPill(duration: String, isPaused: Boolean, modifier: Modifier = Modifier) {
    val blink = rememberInfiniteTransition(label = "recBlink")
    val blinkAlpha = blink.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "recBlinkAlpha"
    )
    Surface(
        color = Color.Black.copy(alpha = 0.55f),
        shape = RoundedCornerShape(50),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (isPaused) {
                Icon(Icons.Default.Pause, contentDescription = stringResource(R.string.paused), tint = Color.White, modifier = Modifier.size(14.dp))
            } else {
                Box(
                    Modifier
                        .size(9.dp)
                        .graphicsLayer { alpha = blinkAlpha.value }
                        .background(RecordRed, CircleShape)
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = clockText(duration),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.graphicsLayer { alpha = if (isPaused) blinkAlpha.value else 1f }
            )
        }
    }
}

/** Tells during a recording that the sound is too loud, and which of the two causes it is; [SoundWarning.NONE] hides it. */
@Composable
fun SoundWarningPill(warning: SoundWarning, modifier: Modifier = Modifier) {
    // Keeps its text while it fades out.
    var last by remember { mutableStateOf(warning) }
    if (warning != SoundWarning.NONE) last = warning
    AnimatedVisibility(
        visible = warning != SoundWarning.NONE,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(200)),
        modifier = modifier,
    ) {
        Surface(color = Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(50)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = WarningAmber, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(last.messageRes?.let { stringResource(it) }.orEmpty(), color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private val WarningAmber = Color(0xFFFFC107)

@Preview(widthDp = 740, heightDp = 140, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun ShutterButtonPreview() {
    Row(
        Modifier.padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ShutterButton(ShutterStyle.PHOTO, isRecording = false, isPanoramaCapturing = false, onCapture = {})
        ShutterButton(ShutterStyle.VIDEO, isRecording = false, isPanoramaCapturing = false, onCapture = {})
        ShutterButton(ShutterStyle.VIDEO, isRecording = true, isPanoramaCapturing = false, onCapture = {})
        ShutterButton(ShutterStyle.PHOTO, isRecording = false, isPanoramaCapturing = false, onCapture = {}, progress = 0.6f)
        ShutterButton(ShutterStyle.SLOW_MOTION, isRecording = false, isPanoramaCapturing = false, onCapture = {})
        ShutterButton(ShutterStyle.PHOTO, isRecording = false, isPanoramaCapturing = false, onCapture = {}, stopCapture = true, stopProgress = { 0.4f })
        ShutterButton(ShutterStyle.PHOTO, isRecording = false, isPanoramaCapturing = false, onCapture = {}, timerRunning = true)
    }
}

@Preview(widthDp = 320, heightDp = 140, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun ShutterButtonPanoramaPreview() {
    Row(
        Modifier.padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ShutterButton(ShutterStyle.PANORAMA, isRecording = false, isPanoramaCapturing = false, onCapture = {})
        ShutterButton(ShutterStyle.PANORAMA, isRecording = false, isPanoramaCapturing = true, onCapture = {})
        RecordingTimerPill("01:23", isPaused = false)
    }
}
