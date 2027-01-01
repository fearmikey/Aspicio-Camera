package com.fearmikey.camera.ui.camera

import android.animation.ValueAnimator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.ui.theme.ViewfinderTheme

/** Explains the palm timer once, the first time the front camera opens with it on ([CameraUiState.showsPalmTimerIntro]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PalmTimerSheet(onDismiss: () -> Unit) {
    // Always dark, like the rest of the camera screen.
    ViewfinderTheme {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            // Light enough to see yourself and try it out.
            scrimColor = Color.Black.copy(alpha = 0.25f),
            dragHandle = { BottomSheetDefaults.DragHandle() },
        ) {
            PalmTimerSheetContent()
        }
    }
}

@Composable
fun PalmTimerSheetContent(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Palm timer", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Text(
            "Hold up an open hand, palm toward the camera, to start a 3-second photo timer. Works with the front and rear cameras.",
            style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        PalmTimerIllustration(
            Modifier
                .widthIn(max = 340.dp)
                .fillMaxWidth()
                .aspectRatio(1.57f)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black)
        )
        Spacer(Modifier.height(20.dp))
        Text(
            "Works best in good light. You can turn it off in Settings > Fast access.",
            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val LOOP_MS = 6000
/** Hand up and recognized, the countdown at 3: what shows with animations turned off. */
private const val STILL_FRAME = 0.36f

/** Someone raises a hand in a phone's viewfinder, the brackets find it, the timer counts down and the photo is taken. */
@Composable
private fun PalmTimerIllustration(modifier: Modifier = Modifier) {
    val loop = if (remember { ValueAnimator.areAnimatorsEnabled() }) {
        rememberInfiniteTransition(label = "palmTimer").animateFloat(
            0f, 1f, infiniteRepeatable(tween(LOOP_MS, easing = LinearEasing)), label = "palmTimerLoop"
        )
    } else null
    val accent = CameraAccent
    val shirt = MaterialTheme.colorScheme.primaryContainer
    val painter = remember { BracketPainter() }
    val measurer = rememberTextMeasurer()
    val digits = remember(measurer) { listOf("3", "2", "1") }
    Canvas(modifier) {
        val t = loop?.value ?: STILL_FRAME
        // Everything in units of the height, so it scales with the card.
        val u = size.height
        val screen = Rect(center.x - 0.42f * u, 0.06f * u, center.x + 0.42f * u, 1.2f * u)
        val corner = CornerRadius(0.1f * u)
        val screenPath = Path().apply { addRoundRect(RoundRect(screen, corner)) }
        drawPath(screenPath, Wall)

        val raised = smooth(ramp(t, 0.06f, 0.2f)) * (1f - smooth(ramp(t, 0.88f, 0.98f)))
        val palm = Offset(center.x + 0.235f * u, (1.2f - 0.7f * raised) * u)
        clipPath(screenPath) {
            person(u, shirt)
            hand(palm, u, shirt)
            if (raised > 0.98f) {
                val found = ramp(t, 0.21f, 0.25f) * (1f - ramp(t, 0.8f, 0.83f))
                val box = floatArrayOf(
                    (palm.x - 0.13f * u) / size.width, (palm.y - 0.2f * u) / size.height,
                    (palm.x + 0.13f * u) / size.width, (palm.y + 0.11f * u) / size.height,
                )
                if (found > 0f) {
                    painter.draw(this, box, 1.15f - 0.15f * found, found, if (t < 0.3f) BracketRole.HAND else BracketRole.HAND_LOCKED, accent, 0f)
                }
            }
            val step = (t - COUNT_FROM) / COUNT_STEP
            if (step >= 0f && step < digits.size) {
                val text = measurer.measure(
                    digits[step.toInt()],
                    TextStyle(color = Color.White, fontWeight = FontWeight.Bold, fontSize = (0.27f * u).toSp()),
                )
                drawText(text, topLeft = Offset(center.x - 0.08f * u - text.size.width / 2f, 0.86f * u - text.size.height / 2f))
            }
            val flash = ramp(t, 0.81f, 0.82f) * (1f - ramp(t, 0.82f, 0.88f))
            if (flash > 0f) drawRect(Color.White.copy(alpha = 0.9f * flash))
        }
        drawRoundRect(Frame, screen.topLeft, screen.size, corner, style = Stroke(0.022f * u))
        drawCircle(Color.Black, 0.024f * u, Offset(center.x, 0.13f * u))
    }
}

private const val COUNT_FROM = 0.33f
private const val COUNT_STEP = 0.16f

private val Wall = Color(0xFF2B3036)
private val Frame = Color(0xFF8A9097)
private val Skin = Color(0xFFC98F6B)
private val SkinLine = Color(0xFFA36F50)
private val Hair = Color(0xFF3B2A22)

private fun DrawScope.person(u: Float, shirt: Color) {
    val x = center.x - 0.08f * u
    drawRoundRect(shirt, Offset(x - 0.27f * u, 0.72f * u), Size(0.54f * u, 0.6f * u), CornerRadius(0.2f * u))
    drawRoundRect(Skin, Offset(x - 0.055f * u, 0.58f * u), Size(0.11f * u, 0.19f * u), CornerRadius(0.05f * u))
    drawCircle(Hair, 0.165f * u, Offset(x, 0.41f * u))
    drawOval(Skin, Offset(x - 0.125f * u, 0.34f * u), Size(0.25f * u, 0.31f * u))
    for (side in intArrayOf(-1, 1)) drawCircle(Hair, 0.014f * u, Offset(x + side * 0.05f * u, 0.47f * u))
    drawArc(
        SkinLine, 20f, 140f, false, Offset(x - 0.045f * u, 0.5f * u), Size(0.09f * u, 0.075f * u),
        style = Stroke(0.014f * u, cap = StrokeCap.Round),
    )
}

/** An open hand, palm to the viewer, with [palm] as its middle, on a sleeve that reaches below the picture. */
private fun DrawScope.hand(palm: Offset, u: Float, shirt: Color) {
    fun finger(dx: Float, length: Float, angle: Float) = rotate(angle, palm + Offset(dx * u, 0f)) {
        drawLine(Skin, palm + Offset(dx * u, 0f), palm + Offset(dx * u, -length * u), 0.036f * u, StrokeCap.Round)
    }
    drawLine(shirt, palm + Offset(0f, 0.16f * u), palm + Offset(-0.03f * u, 0.8f * u), 0.14f * u, StrokeCap.Round)
    drawLine(Skin, palm, palm + Offset(0f, 0.12f * u), 0.075f * u, StrokeCap.Round)
    finger(-0.05f, 0.14f, -10f)
    finger(-0.017f, 0.165f, -3f)
    finger(0.017f, 0.16f, 4f)
    finger(0.05f, 0.13f, 12f)
    drawLine(Skin, palm + Offset(-0.03f * u, 0.04f * u), palm + Offset(-0.105f * u, -0.03f * u), 0.038f * u, StrokeCap.Round)
    drawRoundRect(Skin, palm - Offset(0.068f * u, 0.05f * u), Size(0.136f * u, 0.13f * u), CornerRadius(0.045f * u))
    drawArc(
        SkinLine, 190f, 110f, false, palm + Offset(-0.04f * u, -0.005f * u), Size(0.09f * u, 0.08f * u),
        style = Stroke(0.009f * u, cap = StrokeCap.Round),
    )
}

/** 0 before [from], 1 after [to], straight in between. */
private fun ramp(t: Float, from: Float, to: Float): Float = ((t - from) / (to - from)).coerceIn(0f, 1f)

private fun smooth(x: Float): Float = x * x * (3f - 2f * x)

@Preview(widthDp = 360)
@Composable
private fun PalmTimerSheetPreview() {
    ViewfinderTheme {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) { PalmTimerSheetContent() }
    }
}
