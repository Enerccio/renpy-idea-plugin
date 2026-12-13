package com.github.enerccio.renpy.docs

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.name

/**
 * Ren'Py's manual as the SDK ships it (the Sphinx HTML pages in `doc/`): its documented objects (`config.name`,
 * `renpy.pause`, `Character`, style, transform and screen properties) and its sections (`show`
 * statement, `vbox`, ATL's `repeat`), for the docs shown on hover. Read once per SDK.
 */
class RenpyManual private constructor(val dir: Path, val version: String) {
    /** A piece of the manual: [definition] is the signature of an object, or null for a section. */
    class Entry(val page: String, val anchor: String, val definition: String?, val html: String)

    private val objects = HashMap<String, Entry>()
    private val sections = HashMap<String, MutableList<Entry>>()

    init {
        Files.list(dir).use { files ->
            files.filter { it.extension == "html" }.sorted().forEach { read(it) }
        }
    }

    /** A documented object by its id: `renpy.pause`, `Character`, `config.name`, `gui.text_size`. */
    fun api(name: String): Entry? = objects[name] ?: objects["var-$name"]

    /** A style, transform or screen property: [kind] is "style", "transform" or "screen". */
    fun property(kind: String, name: String): Entry? = objects["$kind-property-$name"]

    /** A section by its anchor, on [page] if given (statements of the same name are on several pages). */
    fun section(anchor: String, page: String? = null): Entry? =
        sections[anchor]?.let { list -> if (page == null) list.firstOrNull() else list.firstOrNull { it.page == page } }

    /** A Ren'Py statement: `show` is the `show-statement` section, outside screens and ATL. */
    fun statement(word: String): Entry? =
        STATEMENT_ALIASES[word]?.let { section(it) }
            ?: sections["$word-statement"]?.firstOrNull { it.page != "transforms.html" && it.page != "screens.html" }
            ?: sections["$word-statement"]?.firstOrNull()

    /** A screen-language statement: `vbox`, `textbutton`, `add`, `has`. */
    fun screenStatement(word: String): Entry? =
        section(word, "screens.html") ?: section("sl-$word", "screens.html") ?: section("$word-statement", "screens.html")

    /** An ATL statement: `repeat`, `parallel`, `on`; or a warper (`linear`, `ease`), which the warpers section lists. */
    fun atlStatement(word: String): Entry? =
        section("$word-statement", "transforms.html")
            ?: section("warpers", "transforms.html")?.takeIf { WARPERS.contains(word) || it.html.contains(">$word<") }

    /** The page [entry] is on, as a link the doc popup opens in the browser. */
    fun url(entry: Entry): String = dir.resolve(entry.page).toUri().toString() + "#" + entry.anchor

    private fun read(file: Path) {
        val page = file.name
        val text = Files.readString(file)
        for (m in DT.findAll(text)) {
            val id = m.groupValues[1]
            if (id in objects) continue
            val dtEnd = text.indexOf("</dt>", m.range.last).takeIf { it >= 0 } ?: continue
            val dt = text.substring(m.range.last + 1, dtEnd)
            val ddStart = text.indexOf("<dd>", dtEnd).takeIf { it >= 0 } ?: continue
            val dd = balanced(text, ddStart + 4, "<dd", "</dd>") ?: continue
            objects[id] = Entry(page, id, clean(dt, page), clean(dd, page))
        }
        for (m in SECTION.findAll(text)) {
            val id = m.groupValues[1]
            val start = m.range.last + 1
            val next = listOf(text.indexOf("<section", start), text.indexOf("</section>", start)).filter { it >= 0 }.minOrNull() ?: text.length
            var body = text.substring(start, next)
            if (body.length > MAX_SECTION) {
                val cut = body.lastIndexOf("</p>", MAX_SECTION).takeIf { it > 0 } ?: MAX_SECTION
                body = body.substring(0, cut) + "</p><p>…</p>"
            }
            sections.getOrPut(id) { ArrayList() } += Entry(page, id, null, clean(body, page))
        }
    }

    /** The text up to the tag that closes the one opened before [from], counting nested ones. */
    private fun balanced(text: String, from: Int, open: String, close: String): String? {
        var depth = 1
        var i = from
        while (depth > 0) {
            val o = text.indexOf(open, i)
            val c = text.indexOf(close, i).takeIf { it >= 0 } ?: return null
            if (o in 0 until c) {
                depth++
                i = o + open.length
            } else {
                depth--
                if (depth == 0) return text.substring(from, c)
                i = c + close.length
            }
        }
        return null
    }

    private fun clean(html: String, page: String): String {
        var s = HEADERLINK.replace(html, "")
        s = IMG.replace(s, "")
        s = HREF.replace(s) { m ->
            val target = m.groupValues[1]
            when {
                target.contains("://") || target.startsWith("mailto:") -> m.value
                target.startsWith("#") -> "href=\"" + dir.resolve(page).toUri() + target + "\""
                else -> "href=\"" + dir.resolve(target).toUri() + "\""
            }
        }
        return s.trim()
    }

    companion object {
        private val DT = Regex("""<dt class="sig sig-object[^"]*" id="([^"]+)">""")
        private val SECTION = Regex("""<section id="([^"]+)">""")
        private val HEADERLINK = Regex("""<a class="headerlink"[^>]*>.*?</a>""", RegexOption.DOT_MATCHES_ALL)
        private val IMG = Regex("""<img[^>]*>""")
        private val HREF = Regex("""href="([^"]*)"""")
        private const val MAX_SECTION = 6000

        private val STATEMENT_ALIASES = mapOf(
            "$" to "one-line-python-statement",
            "style" to "defining-styles-style-statement",
            "menu" to "in-game-menus",
        )
        private val WARPERS = setOf("pause", "linear", "ease", "easein", "easeout")

        private val cache = ConcurrentHashMap<Path, RenpyManual>()

        /** The manual of the project's SDK, or null without one (or an SDK without `doc/`). */
        fun of(project: Project): RenpyManual? {
            val sdk = RenpyProjectSettings.getInstance(project).sdk ?: return null
            return of(sdk.home.resolve("doc"), sdk.version)
        }

        fun of(dir: Path, version: String): RenpyManual? {
            if (!Files.isRegularFile(dir.resolve("index.html"))) return null
            return cache.computeIfAbsent(dir) { RenpyManual(it, version) }
        }
    }
}
