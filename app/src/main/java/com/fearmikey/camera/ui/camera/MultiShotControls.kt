package com.fearmikey.camera.ui.camera

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.domain.model.ScanShots
import com.fearmikey.camera.domain.model.ShotMatch
import kotlin.math.ceil
import kotlin.math.roundToInt

/*
 * Page Scan's multi-shot mode on the viewfinder: the Single / Multi-shot switch, and once the
 * page has been photographed a map of what the close-ups cover, a hint, and Cancel, Undo, Done.
 */

/** Sits above the zoom row: the switch, or the buttons of the scan being taken. */
@Composable
fun MultiShotControls(
    shots: ScanShots,
    scan: MultiShotUiState?,
    enabled: Boolean,
    onShots: (ScanShots) -> Unit,
    onCancel: () -> Unit,
    onUndo: () -> Unit,
    onDone: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val hint = scan?.hint ?: if (shots == ScanShots.MULTI) "First, photograph the whole page" else null
        if (hint != null) {
            Text(
                hint,
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
        Row(
            Modifier
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (scan == null) {
                ScanShots.entries.forEach { choice ->
                    val selected = choice == shots
                    val background by animateColorAsState(if (selected) CameraHighlight else Color.Transparent, tween(160), label = "scanShots")
                    Text(
                        choice.label,
                        color = if (selected) OnCameraHighlight else Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(background)
                            .selectable(selected, enabled = enabled, role = Role.RadioButton) { onShots(choice) }
                            .padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            } else {
                ScanButton(Icons.Default.Close, "Cancel", enabled, onClick = onCancel)
                ScanButton(Icons.AutoMirrored.Filled.Undo, "Undo", enabled, onClick = onUndo)
                ScanButton(Icons.Default.Check, "Done", enabled, primary = true, onClick = onDone)
            }
        }
    }
}

@Composable
private fun ScanButton(icon: ImageVector, label: String, enabled: Boolean, primary: Boolean = false, onClick: () -> Unit) {
    val color = (if (primary) OnCameraAccent else Color.White).copy(alpha = if (enabled) 1f else 0.4f)
    Row(
        Modifier
            .clip(CircleShape)
            .background(if (primary) CameraAccent.copy(alpha = if (enabled) 1f else 0.4f) else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
        Text(label, color = color, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** The coverage map, the merge's progress and the question before the shots are thrown away. */
@Composable
fun MultiShotOverlay(
    scan: MultiShotUiState,
    onDiscard: (Boolean) -> Unit,
    /** Places the coverage map. */
    modifier: Modifier = Modifier,
) {
    CoverageMap(scan, modifier)
    val total = scan.session.closeUps.size
    if (scan.merged != null) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                // Take every touch so the camera UI underneath never reacts.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            CircularProgressIndicator(color = CameraAccent)
            Text("Merging close-up ${(scan.merged + 1).coerceAtMost(total)} of $total", color = Color.White)
        }
    }
    if (scan.askDiscard) {
        AlertDialog(
            onDismissRequest = { onDiscard(false) },
            title = { Text("Discard this scan?") },
            text = { Text(if (total == 0) "The photo of the page will be lost." else "The photo of the page and ${if (total == 1) "1 close-up" else "$total close-ups"} will be lost.") },
            confirmButton = { TextButton(onClick = { onDiscard(true) }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { onDiscard(false) }) { Text("Keep") } },
        )
    }
}

/** The photo of the page, dark where no close-up shows it yet. */
@Composable
private fun CoverageMap(scan: MultiShotUiState, modifier: Modifier) {
    val image = remember(scan.thumbnail) { scan.thumbnail.asImageBitmap() }
    val covered = remember(scan.session) { scan.session.coverage() }
    val count = scan.session.closeUps.size
    val label = if (count == 1) "1 close-up" else "$count close-ups"
    val accent = CameraAccent
    Column(modifier.semantics(mergeDescendants = true) { contentDescription = "Parts of the page covered so far" }, horizontalAlignment = Alignment.CenterHorizontally) {
        val shape = RoundedCornerShape(8.dp)
        Canvas(
            Modifier
                .height(128.dp)
                .aspectRatio(image.width.toFloat() / image.height)
                .clip(shape)
                .border(1.dp, Color.White.copy(alpha = 0.7f), shape),
        ) {
            drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
            // Whole pixels, so that no lines show between the cells.
            fun x(col: Int) = ceil(col * size.width / ShotMatch.GRID_COLS)
            fun y(row: Int) = ceil(row * size.height / ShotMatch.GRID_ROWS)
            for (row in 0 until ShotMatch.GRID_ROWS) for (col in 0 until ShotMatch.GRID_COLS) {
                val done = covered[row * ShotMatch.GRID_COLS + col]
                drawRect(
                    if (done) accent.copy(alpha = 0.35f) else Color.Black.copy(alpha = 0.5f),
                    topLeft = Offset(x(col), y(row)),
                    size = Size(x(col + 1) - x(col), y(row + 1) - y(row)),
                )
            }
        }
        Text(
            label,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .padding(top = 4.dp)
                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
