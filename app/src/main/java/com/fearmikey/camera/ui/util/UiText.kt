package com.fearmikey.camera.ui.util

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * A text that is chosen where there are no resources at hand (the ViewModel, plain functions) and
 * turned into words where it is shown, so it is always in the language the app has at that moment.
 * Arguments can be texts themselves, and [Decimal]s.
 */
@Immutable
@ConsistentCopyVisibility
data class UiText private constructor(
    private val id: Int,
    private val quantity: Int?,
    private val args: List<Any>,
    /** Words that don't come from the app (Android's own error message); everything else is unused then. */
    private val raw: String?,
) {
    fun resolve(resources: Resources): String = resolve(ResourceText(resources))

    /** Separate from [Resources] so that unit tests can read the string files. */
    internal fun resolve(source: TextSource): String {
        if (raw != null) return raw
        val values = args.map {
            when (it) {
                is UiText -> it.resolve(source)
                is Decimal -> it.format(source.numberLocale)
                else -> it
            }
        }.toTypedArray()
        return if (quantity != null) source.plural(id, quantity, values) else source.string(id, values)
    }

    companion object {
        fun of(@StringRes id: Int, vararg args: Any): UiText = UiText(id, null, args.toList(), null)

        fun plural(@PluralsRes id: Int, quantity: Int, vararg args: Any): UiText = UiText(id, quantity, args.toList(), null)

        fun raw(text: String): UiText = UiText(0, null, emptyList(), text)
    }
}

/** A number with [digits] decimals. [trimmed]: a whole number has none ("2", not "2.0"). [signed]: with a plus. */
@Immutable
data class Decimal(val value: Double, val digits: Int = 1, val trimmed: Boolean = false, val signed: Boolean = false) {
    fun format(locale: Locale): String {
        val exact = String.format(Locale.ROOT, "%.${digits}f", value)
        val shownDigits = if (trimmed && exact.substringAfter('.', "").all { it == '0' }) 0 else digits
        return String.format(locale, if (signed) "%+.${shownDigits}f" else "%.${shownDigits}f", value)
    }
}

internal interface TextSource {
    val numberLocale: Locale
    fun string(id: Int, args: Array<Any>): String
    fun plural(id: Int, quantity: Int, args: Array<Any>): String
}

private class ResourceText(private val resources: Resources) : TextSource {
    override val numberLocale: Locale get() = numberLocale(resources)
    override fun string(id: Int, args: Array<Any>): String =
        if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)
    override fun plural(id: Int, quantity: Int, args: Array<Any>): String = resources.getQuantityString(id, quantity, *args)
}

/** What numbers are written in: the language of the texts around them, like the %d in a string resource. */
fun numberLocale(resources: Resources): Locale = resources.configuration.locales.get(0) ?: Locale.US

/** The app's resources, for texts needed outside composition (semantics, dials, toasts). */
@Composable
@ReadOnlyComposable
fun currentResources(): Resources {
    LocalConfiguration.current // recompose when it changes, like stringResource
    return LocalContext.current.resources
}

@Composable
@ReadOnlyComposable
fun UiText.text(): String = resolve(currentResources())

/** A count on its own, in the digits of the app's language. */
@Composable
@ReadOnlyComposable
fun numberText(count: Int): String = String.format(numberLocale(currentResources()), "%d", count)

/** A clock time like "01:23" in the digits of the app's language. */
@Composable
@ReadOnlyComposable
fun clockText(time: String): String {
    val zero = DecimalFormatSymbols.getInstance(numberLocale(currentResources())).zeroDigit
    return time.map { if (it in '0'..'9') zero + (it - '0') else it }.joinToString("")
}

/** What the camera screen's pill says. [busy]: something is being worked on, shown with a spinner. */
@Immutable
data class StatusMessage(val text: UiText, val busy: Boolean = false)
