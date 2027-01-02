package com.fearmikey.camera.ui.util

import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.PortraitAperture
import kotlin.math.roundToInt

// Camera values in words: shutter times, distances, durations.

/** Exposure times of Astro: "20s", "1.5s", "1/4s", "2m", "1m 30s". */
fun astroShutterText(ns: Long): UiText {
    val s = ns / 1e9
    return when {
        s >= 60 && s % 60 < 0.05 -> UiText.of(R.string.unit_minutes, (s / 60).roundToInt())
        s >= 60 -> UiText.of(R.string.unit_minutes_seconds, (s / 60).toInt(), (s % 60).roundToInt())
        s >= 10 -> UiText.of(R.string.unit_seconds, Decimal(s, digits = 0))
        s >= 0.95 -> UiText.of(R.string.unit_seconds, Decimal(s, trimmed = true))
        else -> UiText.of(R.string.unit_seconds_fraction, (1 / s).roundToInt())
    }
}

/** Exposure times of the manual controls: "0.5s", "1/60s". */
fun shutterText(ns: Double): UiText {
    val seconds = ns / 1e9
    return if (seconds >= 0.3) UiText.of(R.string.unit_seconds, Decimal(seconds))
    else UiText.of(R.string.unit_seconds_fraction, (1.0 / seconds).roundToInt())
}

/** A focus distance. Below [infinityBelow] diopters it is infinity. */
fun focusText(diopters: Float, digits: Int, infinityBelow: Float): UiText =
    if (diopters < infinityBelow) UiText.raw("∞") else UiText.of(R.string.unit_meters, Decimal(1.0 / diopters, digits))

fun astroFocusText(diopters: Float): UiText = focusText(diopters, digits = 1, infinityBelow = 0.005f)

/** How many frames an Astro session takes; 0 = until stopped. */
fun astroFramesText(frames: Int): UiText =
    if (frames <= 0) UiText.of(R.string.astro_until_stopped) else UiText.plural(R.plurals.astro_frames, frames, frames)

/** The pause between an Astro session's frames. */
fun astroGapText(ms: Long): UiText = when {
    ms <= 0L -> UiText.of(R.string.astro_no_gap)
    ms < 1_000L -> UiText.of(R.string.astro_gap, Decimal(ms / 1000.0))
    else -> UiText.of(R.string.astro_gap, Decimal((ms / 1000).toDouble(), digits = 0))
}

/** "1h 05m", "12m 30s", "45s". */
fun durationText(ms: Long): UiText {
    val total = (ms / 1000).coerceAtLeast(0).toInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return when {
        h > 0 -> UiText.of(R.string.unit_duration_hours, h, m)
        m > 0 -> UiText.of(R.string.unit_duration_minutes, m, s)
        else -> UiText.of(R.string.unit_seconds, Decimal(s.toDouble(), digits = 0))
    }
}

/** "ƒ/2.8" */
fun apertureText(fNumber: Float): UiText =
    UiText.of(R.string.unit_aperture, Decimal(PortraitAperture.nearest(fNumber).toDouble(), trimmed = true))

/** "+10 dB", "−5 dB", "0 dB". */
fun decibelText(db: Int): UiText = when {
    db > 0 -> UiText.of(R.string.unit_decibels_plus, db)
    db < 0 -> UiText.of(R.string.unit_decibels_minus, -db)
    else -> UiText.of(R.string.unit_decibels, 0)
}

/** Exposure compensation: "0", "+0.3", "-1". */
fun exposureText(index: Int, step: Float, trimmed: Boolean): Decimal =
    if (index == 0) Decimal(0.0, digits = 0) else Decimal((index * step).toDouble(), trimmed = trimmed, signed = true)
