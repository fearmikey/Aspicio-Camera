package com.fearmikey.camera.ui.util

import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.AppIcon
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CaptureProblem
import com.fearmikey.camera.domain.model.CaptureProblemException
import com.fearmikey.camera.domain.model.ConnectedMics
import com.fearmikey.camera.domain.model.MediaKind
import com.fearmikey.camera.domain.model.MicChoice
import com.fearmikey.camera.domain.model.ShotVerdict
import com.fearmikey.camera.domain.model.VideoStabilization
import com.fearmikey.camera.ui.util.StringFiles.english
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The words the UI gives to what the domain layer reports, in the default language. */
class TextsTest {
    private fun shutter(seconds: Double) = english(astroShutterText((seconds * 1e9).toLong()))

    @Test
    fun exposureTimes() {
        assertEquals("20s", shutter(20.0))
        assertEquals("1.5s", shutter(1.5))
        assertEquals("1s", shutter(1.0))
        assertEquals("1/4s", shutter(0.25))
        assertEquals("2m", shutter(120.0))
        assertEquals("1m 30s", shutter(90.0))
        assertEquals("0.5s", english(shutterText(5e8)))
        assertEquals("1.0s", english(shutterText(1e9)))
        assertEquals("1/60s", english(shutterText(1e9 / 60)))
    }

    @Test
    fun durationsAndDistances() {
        assertEquals("1h 05m", english(durationText(65 * 60_000L)))
        assertEquals("12m 30s", english(durationText(750_000L)))
        assertEquals("45s", english(durationText(45_999L)))
        assertEquals("∞", english(astroFocusText(0f)))
        assertEquals("2.0m", english(astroFocusText(0.5f)))
        assertEquals("0.25m", english(focusText(4f, digits = 2, infinityBelow = 0.05f)))
    }

    @Test
    fun astroFramesAndGaps() {
        assertEquals("Until stopped", english(astroFramesText(0)))
        assertEquals("1 frame", english(astroFramesText(1)))
        assertEquals("100 frames", english(astroFramesText(100)))
        assertEquals("No gap", english(astroGapText(0)))
        assertEquals("0.5s gap", english(astroGapText(500)))
        assertEquals("60s gap", english(astroGapText(60_000)))
    }

    @Test
    fun apertureLoudnessAndExposure() {
        assertEquals("ƒ/2.8", english(apertureText(2.8f)))
        assertEquals("ƒ/8", english(apertureText(8f)))
        assertEquals("+10 dB", english(decibelText(10)))
        assertEquals("0 dB", english(decibelText(0)))
        assertEquals("\u221215 dB", english(decibelText(-15)))
        assertEquals("0", exposureText(0, 1f / 3, trimmed = false).format(Locale.US))
        assertEquals("+0.3", exposureText(1, 1f / 3, trimmed = true).format(Locale.US))
        assertEquals("-1", exposureText(-3, 1f / 3, trimmed = true).format(Locale.US))
        assertEquals("-1.0", exposureText(-3, 1f / 3, trimmed = false).format(Locale.US))
    }

    @Test
    fun namesThatMustStayApart() {
        assertEquals("Page Scan", english(CameraMode.SCAN.labelRes))
        assertEquals("Astro", english(CameraMode.ASTRO.labelRes))
        assertEquals(listOf("Off", "Standard", "Strong"), VideoStabilization.entries.map { english(it.labelRes) })
        for (labels in listOf(CameraMode.entries.map { it.labelRes }, MediaKind.entries.map { it.mode.labelRes }, AppIcon.entries.map { it.labelRes })) {
            assertEquals(labels.size, labels.map(StringFiles::english).toSet().size)
        }
    }

    @Test
    fun microphoneStatus() {
        val none = ConnectedMics()
        val wired = ConnectedMics(wired = true)
        val bluetooth = ConnectedMics(bluetooth = true)
        val both = ConnectedMics(wired = true, bluetooth = true)
        fun status(choice: MicChoice, connected: ConnectedMics) = english(micStatusText(choice, connected))

        for (connected in listOf(none, wired, bluetooth, both)) assertEquals("Phone", status(MicChoice.PHONE, connected))
        assertEquals("Bluetooth \u00b7 connected", status(MicChoice.BLUETOOTH, both))
        assertEquals("Bluetooth \u00b7 not connected, using the plugged-in mic", status(MicChoice.BLUETOOTH, wired))
        assertEquals("Bluetooth \u00b7 not connected, using the phone's", status(MicChoice.BLUETOOTH, none))
        assertEquals("Automatic", status(MicChoice.AUTO, none))
        assertEquals("Automatic \u00b7 using the plugged-in mic", status(MicChoice.AUTO, wired))
        assertTrue(status(MicChoice.AUTO, bluetooth).contains("Choose Bluetooth"))
    }

    @Test
    fun refusedCloseUpsSayWhatToDo() {
        val hints = (ShotVerdict.entries - ShotVerdict.MATCHED).map { english(it.hintRes) }
        assertEquals(hints.size, hints.toSet().size)
    }

    @Test
    fun errors() {
        val fallback = R.string.recording_failed
        assertEquals("Video too short", english(errorText(CaptureProblemException(CaptureProblem.VIDEO_TOO_SHORT), fallback)))
        assertEquals(
            "The camera failed 5 frames in a row (reason 1)",
            english(errorText(CaptureProblemException(CaptureProblem.ASTRO_FRAMES_FAILED, 5, 1), fallback)),
        )
        assertEquals("Camera is being used", english(errorText(IllegalStateException("Camera is being used"), fallback)))
        assertEquals("Recording failed", english(errorText(IllegalStateException(), fallback)))
        // Nested: the reason is a text of its own.
        val saved = UiText.plural(R.plurals.astro_saved_in, 3, 3, "DCIM/Astro")
        assertEquals(
            "Stopped: Camera error 4. 3 frames saved in DCIM/Astro",
            english(UiText.of(R.string.astro_stopped, errorText(CaptureProblemException(CaptureProblem.ASTRO_CAMERA_ERROR, 4), fallback), saved)),
        )
        // Every problem has words that take its numbers.
        CaptureProblem.entries.forEach { english(errorText(CaptureProblemException(it, 1, 2), fallback)) }
    }
}
