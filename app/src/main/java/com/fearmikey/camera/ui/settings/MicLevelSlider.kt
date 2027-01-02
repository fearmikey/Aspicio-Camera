package com.fearmikey.camera.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.MicLevel
import com.fearmikey.camera.ui.util.decibelText
import com.fearmikey.camera.ui.util.text
import kotlin.math.roundToInt

/** The "Mic level" slider of the quick settings and the full settings, in steps of 1 dB. */
@Composable
internal fun MicLevelSlider(
    db: Int,
    /** While the thumb moves: only for what is shown. */
    onMove: (Int) -> Unit,
    /** The thumb was let go: store it. */
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val label = stringResource(R.string.mic_level)
    val value = decibelText(db).text()
    Slider(
        value = db.toFloat(),
        onValueChange = { onMove(MicLevel.clamp(it.roundToInt())) },
        onValueChangeFinished = onDone,
        valueRange = MicLevel.MIN_DB.toFloat()..MicLevel.MAX_DB.toFloat(),
        steps = MicLevel.MAX_DB - MicLevel.MIN_DB - 1,
        enabled = enabled,
        // 24 tick marks would only be noise.
        colors = SliderDefaults.colors(
            inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f),
            activeTickColor = Color.Transparent,
            inactiveTickColor = Color.Transparent,
            disabledActiveTickColor = Color.Transparent,
            disabledInactiveTickColor = Color.Transparent,
        ),
        modifier = modifier.semantics {
            contentDescription = label
            stateDescription = value
        },
    )
}

/** What to know about a boost, shown by the slider; null when there is nothing to say. */
@Composable
internal fun micLevelHint(db: Int): String? = if (db > 0) stringResource(R.string.mic_level_boost_hint) else null
