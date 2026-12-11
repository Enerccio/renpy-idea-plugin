package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/** Python's reading of string literals (`literal_eval` of one or more adjacent ones). */
object PyStringLiteral {
    /**
     * The value of [source]: string literals with optional `r`/`u` prefixes, adjacent ones joined, with
     * whitespace, newlines and `\`-newlines between them. Null for anything else (bytes, f-strings, code).
     */
    fun eval(source: String): String? {
        val s = source
        var i = 0
        val out = StringBuilder()
        var any = false
        fun skipSpace() {
            while (i < s.length) {
                when {
                    s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r' || s[i] == '\u000c' -> i++
                    s[i] == '\\' && i + 1 < s.length && s[i + 1] == '\n' -> i += 2
                    else -> return
                }
            }
        }
        skipSpace()
        while (i < s.length) {
            var raw = false
            while (i < s.length && s[i].isLetter()) {
                when (s[i]) {
                    'r', 'R' -> raw = true
                    'u', 'U' -> {}
                    else -> return null
                }
                i++
            }
            if (i >= s.length || (s[i] != '"' && s[i] != '\'')) return null
            val q = s[i]
            val triple = s.startsWith("$q$q$q", i)
            val delimiter = if (triple) "$q$q$q" else "$q"
            i += delimiter.length
            while (true) {
                if (i >= s.length) return null
                if (s.startsWith(delimiter, i)) { i += delimiter.length; break }
                val c = s[i]
                if (!triple && c == '\n') return null
                if (c == '\\' && i + 1 < s.length) {
                    if (raw) { out.append(c).append(s[i + 1]); i += 2; continue }
                    i = escape(s, i, out)
                    continue
                }
                out.append(c)
                i++
            }
            any = true
            skipSpace()
        }
        return if (any) out.toString() else null
    }

    /** Appends the escape at [start] (a backslash) to [out]; returns the index after it. */
    private fun escape(s: String, start: Int, out: StringBuilder): Int {
        val c = s[start + 1]
        var i = start + 2
        when (c) {
            '\n' -> {}
            '\\' -> out.append('\\')
            '\'' -> out.append('\'')
            '"' -> out.append('"')
            'a' -> out.append('\u0007')
            'b' -> out.append('\b')
            'f' -> out.append('\u000c')
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'v' -> out.append('\u000b')
            in '0'..'7' -> {
                var j = start + 1
                while (j < s.length && j < start + 4 && s[j] in '0'..'7') j++
                out.appendCodePoint(s.substring(start + 1, j).toInt(8)); i = j
            }
            'x', 'u', 'U' -> {
                val n = when (c) { 'x' -> 2; 'u' -> 4; else -> 8 }
                val hex = s.substring(start + 2, minOf(s.length, start + 2 + n))
                val code = hex.takeIf { it.length == n }?.toIntOrNull(16)
                if (code == null) { out.append('\\').append(c) } else { out.appendCodePoint(code); i = start + 2 + n }
            }
            else -> out.append('\\').append(c)
        }
        return i
    }
}

/** A string Ren'Py translates with `translate <language> strings:`, where a file has it. */
class RenpyTranslatableString(val text: String, val offset: Int)

/** An `old "…"` line of a `translate <language> strings:` block. */
class RenpyStringTranslation(val language: String, val text: String, val offset: Int)

/**
 * The strings of a game that `translate strings` blocks translate, found as Ren'Py's
 * `renpy.translation.scanstrings` finds them: menu choices and menu captions (the nodes'
 * `get_translation_strings`), and the arguments of `_()`, `__()`, `___()` and `_p()` anywhere in the
 * file's logical lines (comments left out), read as Python strings; `_p` reflows its text.
 */
object RenpyStrings {
    /** scanstrings.STRING_RE. */
    private val STRING_RE = Regex(
        """\b(?:_|__|___|_p)\s*(\((?:[\s\\\n]*[uU]?(?:""" +
            "\"\"\"(?:\\\\.|\\\\\\n|\"{1,2}|[^\\\\\"])*?\"\"\"" +
            "|'''(?:\\\\.|\\\\\\n|'{1,2}|[^\\\\'])*?'''" +
            "|\"(?:\\\\.|\\\\\\n|[^\\\\\"])*\"" +
            "|'(?:\\\\.|\\\\\\n|[^\\\\'])*'" +
            """))+\s*\))""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** The translatable strings of [file], in file order (the same text may repeat). */
    fun scan(file: PsiFile): List<RenpyTranslatableString> {
        val result = ArrayList<RenpyTranslatableString>()
        // Menu choices and the menu's caption.
        PsiTreeUtil.processElements(file) { element ->
            if (element.node.elementType == RenpyElementTypes.MENU) {
                for (item in menuItems(element)) {
                    val literal = firstString(item) ?: continue
                    val text = SayCode.dialogueString(literal.text)?.replace("%%", "%") ?: continue
                    if (text.isNotEmpty()) result += RenpyTranslatableString(text, literal.textRange.startOffset)
                }
            }
            true
        }
        // `_("…")` and friends, comments blanked out.
        val text = blankComments(file)
        for (m in STRING_RE.findAll(text)) {
            val group = m.groups[1]!!
            val inner = group.value.removePrefix("(").removeSuffix(")").replace("\\\n", "")
            var value = PyStringLiteral.eval(inner.trim()) ?: continue
            if (m.value.startsWith("_p")) value = reflow(value)
            if (value.isEmpty()) continue
            val firstQuote = group.range.first + group.value.indexOfFirst { it == '"' || it == '\'' }
            // The literal starts at its prefix, if it has one.
            val start = if (firstQuote > 0 && text[firstQuote - 1] in "uU") firstQuote - 1 else firstQuote
            result += RenpyTranslatableString(value, start)
        }
        return result.sortedBy { it.offset }
    }

    /** The menu's choices and caption: say lines and choices directly in its block. */
    private fun menuItems(menu: PsiElement): List<PsiElement> =
        menu.children.filter { it.node.elementType == RenpyElementTypes.BLOCK }.flatMap { it.children.toList() }.filter {
            val type = it.node.elementType
            type == RenpyElementTypes.MENU_CHOICE ||
                // A speaker-less line is the caption; with a speaker it is dialogue.
                (type == RenpyElementTypes.SAY && it.firstChild?.node?.elementType == RenpyTokenTypes.STRING)
        }

    private fun firstString(statement: PsiElement): PsiElement? =
        generateSequence(statement.firstChild) { it.nextSibling }.firstOrNull { it.node.elementType == RenpyTokenTypes.STRING }

    private fun blankComments(file: PsiFile): String {
        val chars = file.text.toCharArray()
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            if (leaf.node.elementType == RenpyTokenTypes.COMMENT) {
                val r = leaf.textRange
                for (i in r.startOffset until r.endOffset) if (chars[i] != '\n') chars[i] = ' '
            }
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        return String(chars)
    }

    /** `renpy.minstore._p`. */
    fun reflow(s: String): String {
        val lines = s.split("\n").map { it.trim() }.toMutableList()
        if (lines.isNotEmpty() && lines.first().isEmpty()) lines.removeAt(0)
        if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)
        val rv = StringBuilder()
        val para = ArrayList<String>()
        for (l in lines) {
            when {
                l.isEmpty() -> { rv.append(para.joinToString(" ")).append("\n\n"); para.clear() }
                Regex("""\{p[^}]*}$""").containsMatchIn(l) -> { para += l; rv.append(para.joinToString(" ")); para.clear() }
                else -> para += l
            }
        }
        rv.append(para.joinToString(" "))
        return rv.toString()
    }

    private val TRANSLATE_STRINGS = Regex("""(?m)^\uFEFF?([ \t]*)translate[ \t]+([A-Za-z_][A-Za-z_0-9]*)[ \t]+strings[ \t]*:[ \t]*(?:#.*)?$""")
    private val OLD = Regex("""(?m)^([ \t]*)old[ \t]+(.*)$""")

    /** The `old` lines of the `translate <language> strings:` blocks in [text]. */
    fun translations(text: CharSequence): List<RenpyStringTranslation> {
        val result = ArrayList<RenpyStringTranslation>()
        for (block in TRANSLATE_STRINGS.findAll(text)) {
            val indent = block.groupValues[1].length
            val language = block.groupValues[2]
            // The block: the lines after it that are blank, comments or indented deeper.
            var end = block.range.last + 1
            val lines = Regex("""(?m)^.*$""").findAll(text, minOf(end + 1, text.length))
            for (line in lines) {
                val l = line.value
                if (l.isBlank()) { end = line.range.last + 1; continue }
                val lineIndent = l.length - l.trimStart().length
                if (lineIndent <= indent) break
                end = line.range.last + 1
            }
            for (old in OLD.findAll(text.subSequence(0, end), block.range.last)) {
                val value = PyStringLiteral.eval(old.groupValues[2].substringBeforeLastComment()) ?: continue
                result += RenpyStringTranslation(language, value, old.range.first + old.groupValues[1].length)
            }
        }
        return result
    }

    /** `"a" # comment` → `"a"`: a `#` after the last quote starts a comment. */
    private fun String.substringBeforeLastComment(): String {
        val lastQuote = maxOf(lastIndexOf('"'), lastIndexOf('\''))
        val hash = indexOf('#', lastQuote + 1)
        return if (hash >= 0) substring(0, hash) else this
    }

    /** What a string literal of [file]'s text may mean: read by Ren'Py's lexer, or as Python. */
    fun literalValues(file: PsiFile): Set<String> {
        val result = HashSet<String>()
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            if (leaf.node.elementType == RenpyTokenTypes.STRING) {
                SayCode.dialogueString(leaf.text)?.let { result += it }
                PyStringLiteral.eval(leaf.text)?.let { result += it }
            }
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        return result
    }
}
