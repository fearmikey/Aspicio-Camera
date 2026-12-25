package com.fearmikey.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.fearmikey.camera.data.engine.stabilizer.ClipTrace
import com.fearmikey.camera.data.engine.stabilizer.GuidedCalibration
import com.fearmikey.camera.domain.stabilizer.GuidedDelay
import com.fearmikey.camera.ui.theme.CameraAppTheme
import kotlinx.coroutines.delay

/**
 * The guided calibration of video stabilization: the user points the phone at something and tilts it for some seconds.
 * Opened from Settings > Video and from the setup, only ever by the user. A screen of its own, so the camera screen's
 * settings aren't touched. Leaving it in any way ends the measurement (GuidedCalibration.finish).
 */
class StabilizerCalibrationActivity : ComponentActivity() {
    private lateinit var calibration: GuidedCalibration
    private lateinit var viewfinder: PreviewView

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) calibration.open(this, viewfinder.surfaceProvider) else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        calibration = GuidedCalibration(applicationContext)
        viewfinder = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            calibration.open(this, viewfinder.surfaceProvider)
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
        val showValue = ClipTrace.enabled(this)
        setContent {
            CameraAppTheme {
                val state by calibration.state.collectAsState()
                val measuring = state is GuidedCalibration.State.Measuring
                LaunchedEffect(measuring) {
                    keepSteady(measuring)
                    while (measuring) {
                        delay(1_000)
                        calibration.watch()
                    }
                }
                CalibrationScreen(
                    state = state,
                    showValue = showValue,
                    onBack = ::finish,
                    onStart = {
                        calibration.again()
                        calibration.start()
                    },
                    onCancel = { calibration.cancel("canceled") },
                    onReopen = ::recreate,
                    viewfinder = { modifier -> AndroidView(factory = { viewfinder }, modifier = modifier) },
                )
            }
        }
    }

    /** While measuring the screen stays on and doesn't turn with the phone. */
    private fun keepSteady(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /** Another app, a call, the lock screen: the measurement ends, and starts anew when the user wants. */
    override fun onPause() {
        calibration.cancel("the app was left")
        super.onPause()
    }

    override fun onDestroy() {
        calibration.release()
        super.onDestroy()
    }

    companion object {
        fun open(context: Context) = context.startActivity(Intent(context, StabilizerCalibrationActivity::class.java))
    }
}

/** What to do about what is in the way. */
internal fun calibrationHint(hint: GuidedDelay.Hint): String? = when (hint) {
    GuidedDelay.Hint.NONE -> null
    GuidedDelay.Hint.DARK -> "It's too dark here. Find better light."
    GuidedDelay.Hint.DETAIL -> "There's too little detail. Point at something with more texture, like a bookshelf or a tree."
    GuidedDelay.Hint.MOVE_MORE -> "Tilt the phone a little more."
    GuidedDelay.Hint.MOVE_SLOWER -> "A little slower."
    GuidedDelay.Hint.UP_AND_DOWN -> "Tilt it up and down, too."
    GuidedDelay.Hint.SIDE_TO_SIDE -> "Tilt it from side to side, too."
    GuidedDelay.Hint.OTHERS_MOVE -> "The picture doesn't follow the phone. Point at something farther away, with nothing moving in front of it."
    GuidedDelay.Hint.TOO_CLOSE -> "That's too close. Point at something farther away."
}

/** Title, text and buttons of a state. */
private class Words(val title: String, val text: String, val primary: String, val onPrimary: () -> Unit, val primaryOn: Boolean = true, val secondary: Pair<String, () -> Unit>? = null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalibrationScreen(
    state: GuidedCalibration.State,
    showValue: Boolean,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onReopen: () -> Unit,
    viewfinder: @Composable (Modifier) -> Unit,
) {
    val words = when (state) {
        is GuidedCalibration.State.Ready -> Words(
            "Point and tilt",
            "Point at something detailed and well lit, across the room or outside. Tap Start, then gently tilt the phone up and down and side to side. It takes about 15 seconds.",
            "Start", onStart, primaryOn = state.open, secondary = "Not now" to onBack,
        )
        is GuidedCalibration.State.Measuring -> Words(
            "Keep tilting gently",
            calibrationHint(state.hint) ?: "Up and down, then side to side, about once a second.",
            "Cancel", onCancel,
        )
        is GuidedCalibration.State.Done -> Words(
            "Done",
            "Standard stabilization can now keep videos steadier when you pan or zoom in far." +
                if (showValue) "\n\nTest build: the motion sensor is %.1f ms late (%s).".format(state.lateMs, state.each.joinToString { "%.1f".format(it) }) else "",
            "Close", onBack, secondary = "Measure again" to onStart,
        )
        is GuidedCalibration.State.Failed -> Words(
            "Couldn't measure",
            (calibrationHint(state.hint)?.plus(" ") ?: "") + "Nothing has changed: videos are stabilized as before.",
            "Try again", onStart, secondary = "Close" to onBack,
        )
        GuidedCalibration.State.NoCamera -> Words(
            "The camera isn't available",
            "Another app may be using it. Nothing has changed: videos are stabilized as before.",
            "Try again", onReopen, secondary = "Close" to onBack,
        )
    }
    val progress = (state as? GuidedCalibration.State.Measuring)?.progress
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Calibrate stabilization", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        val frame = Modifier.clip(RoundedCornerShape(24.dp)).background(Color.Black)
        if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            Row(Modifier.padding(padding).fillMaxSize().padding(horizontal = 24.dp).padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight().then(frame)) { viewfinder(Modifier.fillMaxSize().semantics { contentDescription = "Viewfinder" }) }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Explanation(words, progress, Modifier.weight(1f))
                    Buttons(words)
                }
            }
        } else {
            Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
                // With a large font the text needs the room more than the viewfinder does.
                Box(Modifier.weight(1f).fillMaxWidth().then(frame)) { viewfinder(Modifier.fillMaxSize().semantics { contentDescription = "Viewfinder" }) }
                Spacer(Modifier.height(16.dp))
                Explanation(words, progress, if (LocalConfiguration.current.fontScale > 1.3f) Modifier.weight(1.2f) else Modifier.heightIn(min = 176.dp))
                Buttons(words)
            }
        }
    }
}

@Composable
private fun Explanation(words: Words, progress: Float?, modifier: Modifier) {
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Progress" })
            Spacer(Modifier.height(16.dp))
        }
        // Read out when it changes: nobody can look at the text while tilting the phone.
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(words.title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(8.dp))
            Text(words.text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun Buttons(words: Words) {
    Button(onClick = words.onPrimary, enabled = words.primaryOn, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(words.primary) }
    val second = words.secondary
    if (second != null) {
        TextButton(onClick = second.second, modifier = Modifier.fillMaxWidth()) { Text(second.first) }
    } else {
        Spacer(Modifier.height(48.dp)) // the first button stays where it is
    }
}

@Preview(name = "Calibration: measuring", widthDp = 393, heightDp = 852)
@Composable
private fun CalibrationMeasuringPreview() {
    CameraAppTheme {
        CalibrationScreen(GuidedCalibration.State.Measuring(0.4f, GuidedDelay.Hint.MOVE_MORE), false, {}, {}, {}, {}, { Box(it) })
    }
}

@Preview(name = "Calibration: large font", widthDp = 393, heightDp = 852, fontScale = 2f)
@Composable
private fun CalibrationReadyPreview() {
    CameraAppTheme {
        CalibrationScreen(GuidedCalibration.State.Ready(true), false, {}, {}, {}, {}, { Box(it) })
    }
}
