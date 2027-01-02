package com.fearmikey.camera.ui.util

import com.fearmikey.camera.R
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The app's string files, read from the source tree: unit tests have no Android resources. */
object StringFiles {
    sealed interface Entry {
        val translatable: Boolean
    }

    data class Text(val raw: String, override val translatable: Boolean, val formatted: Boolean) : Entry

    data class Plural(val items: Map<String, String>, override val translatable: Boolean) : Entry

    val main: File = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    val resDir = File(main, "res")

    fun load(dir: File): Map<String, Entry> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val out = mutableMapOf<String, Entry>()
        dir.listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }.orEmpty().forEach { file ->
            val children = factory.newDocumentBuilder().parse(file).documentElement.childNodes
            for (i in 0 until children.length) {
                val el = children.item(i) as? Element ?: continue
                val name = el.getAttribute("name")
                val translatable = el.getAttribute("translatable") != "false"
                val items = el.getElementsByTagName("item")
                check(name !in out) { "$name is in ${dir.name} twice" }
                out[name] = when (el.tagName) {
                    "string" -> Text(el.textContent, translatable, el.getAttribute("formatted") != "false")
                    "plurals" -> Plural(
                        (0 until items.length).map { items.item(it) as Element }.associate { it.getAttribute("quantity") to it.textContent }, translatable,
                    )
                    else -> error("${file.name}: unexpected <${el.tagName}>")
                }
            }
        }
        return out
    }

    /** What Android makes of the escapes in a string file. */
    fun unescape(raw: String): String {
        val text = raw.trim().let { if (it.length > 1 && it.startsWith('"') && it.endsWith('"') && !it.endsWith("\\\"")) it.substring(1, it.length - 1) else it }
        return Regex("""\\(u[0-9a-fA-F]{4}|.)""").replace(text) { m ->
            when (val c = m.groupValues[1]) {
                "n" -> "\n"
                else -> if (c.length == 5) c.drop(1).toInt(16).toChar().toString() else c
            }
        }
    }

    private val defaults by lazy { load(File(resDir, "values")) }
    private val names: Map<Int, String> by lazy {
        (R.string::class.java.fields + R.plurals::class.java.fields).associate { it.getInt(null) to it.name }
    }

    /** The default (US English) texts. */
    internal val english = object : TextSource {
        override val numberLocale: Locale = Locale.US
        override fun string(id: Int, args: Array<Any>): String {
            val text = unescape((defaults.getValue(names.getValue(id)) as Text).raw)
            return if (args.isEmpty()) text else String.format(Locale.US, text, *args)
        }

        override fun plural(id: Int, quantity: Int, args: Array<Any>): String {
            val items = (defaults.getValue(names.getValue(id)) as Plural).items
            return String.format(Locale.US, unescape(items.getValue(if (quantity == 1) "one" else "other")), *args)
        }
    }

    fun english(text: UiText): String = text.resolve(english)
    fun english(id: Int): String = english.string(id, emptyArray())
}
