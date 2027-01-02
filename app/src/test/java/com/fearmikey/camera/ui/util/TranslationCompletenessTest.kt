package com.fearmikey.camera.ui.util

import com.fearmikey.camera.ui.util.StringFiles.Plural
import com.fearmikey.camera.ui.util.StringFiles.Text
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Every language has every translatable text of `values/strings_*.xml`, with the same arguments and
 * the plural forms its grammar needs. Otherwise part of the app silently shows English, or crashes
 * on a wrong argument.
 */
class TranslationCompletenessTest {
    private val defaults = StringFiles.load(File(StringFiles.resDir, "values")).filterValues { it.translatable }

    /** "values-de" and its tag "de"; "iw" is the folder name Android wants for Hebrew. */
    private val folders = StringFiles.resDir.listFiles { f -> f.name.startsWith("values-") && File(f, "strings_common.xml").exists() }
        .orEmpty().associateBy { it.name.removePrefix("values-").replace("-r", "-").replace("iw", "he") }

    @Test
    fun theListOfLanguagesMatchesTheFiles() {
        val offered = Language.entries.map { it.tag }.toSet()
        assertEquals("res/values-*", offered - "en", folders.keys)
        val config = Regex("android:name=\"([^\"]+)\"").findAll(File(StringFiles.resDir, "xml/locales_config.xml").readText())
        assertEquals("res/xml/locales_config.xml", offered, config.map { it.groupValues[1] }.toSet())
    }

    @Test
    fun everyLanguageHasEveryText() = check { tag, texts ->
        (defaults.keys - texts.keys).map { "$tag: missing $it" } + (texts.keys - defaults.keys).map { "$tag: unknown or not translatable $it" } +
            defaults.filter { (name, text) -> texts[name]?.let { it::class != text::class } == true }.map { "$tag: ${it.key} is another type" }
    }

    @Test
    fun argumentsAreTheSame() = check { tag, texts ->
        texts.flatMap { (name, text) ->
            when (val default = defaults[name]) {
                is Text -> listOfNotNull("$tag: $name".takeIf { arguments((text as Text).raw) != arguments(default.raw) })
                is Plural -> {
                    val wanted = arguments(default.items.getValue("other"))
                    (text as Plural).items.filter { (quantity, words) ->
                        val has = arguments(words)
                        // "one frame", "two frames": some languages say these without the number.
                        val inWords = tag in COUNTS_IN_WORDS && quantity in setOf("one", "two") && wanted.containsAll(has) && wanted.size - has.size == 1
                        has != wanted && !inWords
                    }.map { "$tag: $name, ${it.key}" }
                }
                null -> emptyList()
            }
        }
    }

    @Test
    fun pluralsHaveEveryForm() = check { tag, texts ->
        texts.filterValues { it is Plural }.filter { (it.value as Plural).items.keys != PLURAL_FORMS.getValue(tag) }.map { "$tag: ${it.key}" }
    }

    /** Formats each text like Android would: a stray % or a wrong type throws here. */
    @Test
    fun everyTextCanBeShown() = check { tag, texts ->
        fun fails(words: String): Boolean {
            val arguments = arguments(words)
            if (arguments.isEmpty()) return false
            val count = arguments.maxOf { it.drop(1).substringBefore('$').toInt() }
            val values = Array<Any>(count) { i -> if (arguments.any { it.startsWith("%${i + 1}$") && it.endsWith("d") }) 3 else "x" }
            return runCatching { String.format(Locale.forLanguageTag(tag), StringFiles.unescape(words), *values) }.isFailure
        }
        texts.flatMap { (name, text) ->
            val words = if (text is Text) listOf(text.raw) else (text as Plural).items.values
            // An apostrophe or quote without a backslash disappears on the phone.
            words.filter { it.isBlank() || fails(it) || Regex("""(?<!\\)['"]""").containsMatchIn(it) }.map { "$tag: $name: $it" }
        }
    }

    private fun check(problems: (String, Map<String, StringFiles.Entry>) -> List<String>) {
        val found = folders.toSortedMap().flatMap { (tag, dir) -> problems(tag, StringFiles.load(dir)) }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    private fun arguments(text: String) = ARGUMENT.findAll(text).map { it.value }.sorted().toList()

    private companion object {
        val ARGUMENT = Regex("""%\d+\$[-#+ 0,(]*\d*(\.\d+)?[a-zA-Z]""")
        val COUNTS_IN_WORDS = setOf("ar", "he")
        private val two = setOf("one", "other")
        private val withMillions = setOf("one", "many", "other")
        private val slavic = setOf("one", "few", "many", "other")

        /** The forms Android looks up for whole numbers (Unicode CLDR). In the languages of [withMillions], "many" is for whole millions. */
        val PLURAL_FORMS = mapOf(
            "ar" to setOf("zero", "one", "two", "few", "many", "other"), "he" to setOf("one", "two", "other"),
            "cs" to slavic, "pl" to slavic, "ru" to slavic, "zh-CN" to setOf("other"),
            "de" to two, "fa" to two, "nl" to two, "tr" to two, "ur" to two,
            "es" to withMillions, "fr" to withMillions, "it" to withMillions, "pt" to withMillions,
        )
    }
}
