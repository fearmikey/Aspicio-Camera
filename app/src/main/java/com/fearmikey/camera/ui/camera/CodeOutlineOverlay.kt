package com.fearmikey.camera.ui.camera

import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.OutputTransform
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import com.fearmikey.camera.data.engine.analysis.CodeScanFrame
import com.fearmikey.camera.domain.model.TrackedBox
import kotlinx.coroutines.flow.StateFlow

/**
 * Outlines the QR codes/barcodes currently in view on top of the viewfinder. Corners come from
 * the analysis frame and are mapped onto the [previewView] with CameraX's CoordinateTransform,
 * so they line up regardless of aspect ratio, crop or camera facing. Must be laid out with the
 * same bounds as [previewView].
 */
@androidx.annotation.OptIn(TransformExperimental::class)
@Composable
fun CodeOutlineOverlay(
    frameFlow: StateFlow<CodeScanFrame?>,
    previewView: PreviewView?,
    modifier: Modifier = Modifier,
) {
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val cache = remember { TransformCache() }
    val tracker = rememberBoxTrackerState(channels = 8, factory = {
        TrackedBox(channels = 8, holdNs = CODE_HOLD_NS, fadeOutNs = 260_000_000L)
    })

    // Corners in view fractions, keyed by code text, handed to the tracker per analyzed frame
    // (~7 a second); it moves the outlines every display frame and fades codes that left.
    LaunchedEffect(frameFlow, previewView, viewSize) {
        if (viewSize == IntSize.Zero) return@LaunchedEffect
        frameFlow.collect { f ->
            val now = System.nanoTime()
            if (f == null) {
                tracker.submit(emptyList(), now)
                return@collect
            }
            val transform = cache.get(f.transform, previewView, viewSize) ?: return@collect
            val codes = f.codes.filter { it.text in f.inView && it.corners.size == 8 }
            tracker.submit(
                codes.map { code ->
                    val pts = FloatArray(8) { i -> code.corners[i] * if (i % 2 == 0) f.frameWidth else f.frameHeight }
                    transform.mapPoints(pts)
                    FloatArray(8) { i -> pts[i] / if (i % 2 == 0) viewSize.width else viewSize.height }
                },
                now,
                codes.map { it.text },
            )
        }
    }

    TrackedBoxesCanvas(tracker, roleOf = { BracketRole.CODE }, modifier = modifier.onSizeChanged { viewSize = it })
}

/** A code missed for a decode or two keeps its outline (the scanner reads every 4th frame). */
private const val CODE_HOLD_NS = 400_000_000L

/**
 * Caches the analysis->preview CoordinateTransform. The analyzer reuses one source transform per
 * binding, and the preview transform only changes with the view size or a rebind (which also
 * creates a new source), so recomputing on those keys is enough. Nulls are not cached because the
 * preview transform is unavailable until the first frame is shown. Shared with
 * PortraitFaceOverlay.
 */
@androidx.annotation.OptIn(TransformExperimental::class)
internal class TransformCache {
    private var source: OutputTransform? = null
    private var view: PreviewView? = null
    private var size = IntSize.Zero
    private var transform: CoordinateTransform? = null

    fun get(newSource: OutputTransform?, newView: PreviewView?, newSize: IntSize): CoordinateTransform? {
        if (newSource == null || newView == null || newSize == IntSize.Zero) return null
        val cached = transform
        if (cached != null && newSource === source && newView === view && newSize == size) return cached
        val target = newView.outputTransform ?: return null
        return CoordinateTransform(newSource, target).also {
            source = newSource
            view = newView
            size = newSize
            transform = it
        }
    }
}
