package com.fearmikey.camera.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * New text on screen belongs in res/values/strings_*.xml, or it can't be translated. This looks for
 * sentences and words in the Kotlin files that draw the UI. Words nobody translates go into [ALLOWED];
 * previews, logs, annotations and animation labels are left out.
 */
class HardcodedTextTest {
    @Test
    fun theUiHasNoTextOfItsOwn() {
        val root = File(StringFiles.main, "java/com/fearmikey/camera")
        val files = root.listFiles { f -> f.extension == "kt" }.orEmpty().toList() + File(root, "ui").walk().filter { it.extension == "kt" }
        assertTrue("no UI files found", files.size > 30)
        val found = files.flatMap { file -> texts(file.readText()).map { (line, text) -> "${file.name}:$line $text" } }
        assertEquals("Move these to res/values/strings_*.xml:\n" + found.joinToString("\n"), 0, found.size)
    }

    @Test
    fun theCheckFindsText() {
        val source = """
            // Text("In a comment")
            Text("Hold still")
            val a = if (x) "Cancel" else "modeRow"
            Text("${'$'}count photos ${'$'}{if (one) "left" else "Gone"}")
            Log.w(TAG, "Something failed")
            val b by animate(label = "Big box")
            @Preview(name = "Some preview")
            private fun Shown() {
                Text("Only in the preview")
            }

            Icon(contentDescription = "Back")
        """.trimIndent()
        assertEquals(listOf("Hold still", "Cancel", "Back"), texts(source).map { it.second }.filter { "photos" !in it })
        assertEquals(4, texts(source).size)
    }

    private fun texts(source: String): List<Pair<Int, String>> {
        val code = withoutPreviews(source)
        val lines = code.split('\n')
        return literals(code).filter { (line, text) ->
            val before = lines[line - 1].substringBefore("\"" + text.take(20))
            val words = text.replace(Regex("""\\[nt"]"""), " ").replace(Regex("""\$\{[^}]*\}|\$\w+"""), "")
            val isText = Regex("""\p{L}{2,}[,.:]?\s+\S*\p{L}|^\p{Lu}\p{Ll}+$""").containsMatchIn(words.trim())
            // "$count photos": one word, but not the name of something.
            val isCounted = '$' in text && Regex("""\s\p{L}{2,}|\p{L}{2,}\s""").containsMatchIn(words)
            (isText || isCounted) && text !in ALLOWED && "Log." !in before && !before.trimStart().startsWith("@") &&
                !before.endsWith("label = ") && "TAG" !in before
        }
    }

    /** The same number of lines, with each @Preview function emptied. */
    private fun withoutPreviews(source: String): String =
        Regex("""(?ms)^@(?:[\w.]+\.)?Preview\b.*?^}$""").replace(source) { m -> "\n".repeat(m.value.count { it == '\n' }) }

    /** String literals outside comments with their lines; templates stay in the text. */
    private fun literals(s: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        fun end(start: Int): Int {
            if (s.startsWith("\"\"\"", start)) return s.indexOf("\"\"\"", start + 3) + 3
            var i = start + 1
            while (s[i] != '"') {
                when {
                    s[i] == '\\' -> i += 2
                    s.startsWith("\${", i) -> {
                        var depth = 1
                        i += 2
                        while (depth > 0) {
                            if (s[i] == '"') { i = end(i); continue }
                            if (s[i] == '{') depth++
                            if (s[i] == '}') depth--
                            i++
                        }
                    }
                    else -> i++
                }
            }
            return i + 1
        }
        var i = 0
        while (i < s.length) {
            when {
                s.startsWith("//", i) -> i = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                s.startsWith("/*", i) -> i = s.indexOf("*/", i + 2) + 2
                s[i] == '\'' -> i = s.indexOf('\'', if (s[i + 1] == '\\') i + 3 else i + 2) + 1
                s[i] == '"' -> {
                    val next = end(i)
                    out += s.substring(0, i).count { it == '\n' } + 1 to s.substring(i, next).trim('"')
                    i = next
                }
                else -> i++
            }
        }
        return out
    }

    private companion object {
        val ALLOWED = setOf(
            // Names of libraries and their license.
            "AndroidX (Compose, CameraX, DataStore, Lifecycle, Media3)", "Guava, Dagger (used by CameraX)", "OpenCV 4.12", "ZXing 3.6",
            "Kotlin standard library & coroutines", "Apache License 2.0",
            // A badge like 4K and FHD.
            "Max",
            // For the log.
            "the app was left",
        ) + Language.entries.map { it.nativeName }
    }
}
