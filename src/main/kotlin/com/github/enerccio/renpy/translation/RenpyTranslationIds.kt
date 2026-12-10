package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.security.MessageDigest

/**
 * The translation identifiers Ren'Py gives dialogue (`start_915cb944`), worked out the way
 * `renpy.translation.Restructurer` does: the md5 of the say statement's canonical code
 * (`Say.get_code`), prefixed by the label it follows, made unique within the file.
 */
object RenpyTranslationIds {
    /** Every say statement of [file] with its identifier, in document order. */
    fun ids(file: PsiFile): Map<PsiElement, String> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(compute(file), file)
    }

    fun idOf(say: PsiElement): String? = ids(say.containingFile ?: return null)[say]

    /** The say statement of [file] that has [id]. */
    fun sayWithId(file: PsiFile, id: String): PsiElement? = ids(file).entries.firstOrNull { it.value == id }?.key

    /**
     * Mirrors `Restructurer.callback`: each statement list is walked in order, nested blocks
     * first; `voice` and `nvl clear` wait for the next say line and share its translation; a group
     * that ends without a say gets an identifier of its own (mapped to its first statement).
     */
    private fun compute(file: PsiFile): Map<PsiElement, String> {
        val result = LinkedHashMap<PsiElement, String>()
        var label: String? = null
        val used = HashSet<String>()
        // Identifiers set with `id` are taken before any are made.
        val explicit = HashSet<String>()
        com.intellij.psi.util.PsiTreeUtil.processElements(file) { e ->
            if (e.node.elementType == RenpyElementTypes.SAY) SayCode.parse(e.text)?.explicitId?.let { explicit += it }
            true
        }

        fun create(group: List<PsiElement>, codes: List<String>, explicitId: String?) {
            val digest = md5(codes)
            val base = (label?.replace('.', '_')?.plus("_") ?: "") + digest
            var id = base
            var i = 0
            while (id in used || id in explicit) id = base + "_" + (++i)
            used += id
            if (explicitId != null) used += explicitId
            val target = group.lastOrNull { it.node.elementType == RenpyElementTypes.SAY } ?: group.first()
            result[target] = explicitId ?: id
        }

        fun processList(statements: List<PsiElement>) {
            val group = ArrayList<PsiElement>()
            fun flush() {
                if (group.isNotEmpty()) create(group, group.map { statementLine(it) }, null)
                group.clear()
            }
            fun say(e: PsiElement, interact: Boolean) {
                val code = SayCode.parse(e.text, interact)
                if (code == null) {
                    flush()
                    return
                }
                group += e
                val says = group.filter { it.node.elementType == RenpyElementTypes.SAY }
                val codes = says.map { if (it === e) code.code else SayCode.parse(it.text, true)?.code.orEmpty() }
                create(ArrayList(group), codes, code.explicitId)
                group.clear()
            }
            for (child in statements) {
                val type = child.node.elementType
                when {
                    // Translations, code, screens and the like hold no dialogue.
                    type == RenpyElementTypes.TRANSLATE || type == RenpyElementTypes.PYTHON -> flush()
                    child is RenpyDeclaration && child.kind != RenpyDeclKind.LABEL -> flush()
                    child is RenpyDeclaration -> {
                        val name = child.name?.let { RenpyPsiUtil.fullLabelName(child, it) }
                        val header = child.text.substringBefore('\n').substringBefore('#').trimEnd()
                        // A hidden label, or one starting with `_` (an "alternate"), keeps the current label.
                        if (name != null && !Regex("""\bhide\s*:?$""").containsMatchIn(header) && !name.startsWith("_")) label = name
                        processList(blockStatements(child))
                        flush()
                    }
                    type == RenpyElementTypes.SAY -> say(child, interact = true)
                    type == RenpyElementTypes.MENU -> {
                        // `menu name:` is a label as well.
                        Regex("""^\s*menu\s+([A-Za-z_][A-Za-z_0-9]*)""").find(child.text)?.groupValues?.get(1)
                            ?.takeIf { !it.startsWith("_") }?.let { label = it }
                        flush()
                        // The menu's say line belongs to the enclosing list; its choices are blocks of their own.
                        val items = blockStatements(child)
                        // Only a line with a speaker is a say: a narrator line is the menu's caption, a string.
                        items.firstOrNull { it.node.elementType == RenpyElementTypes.SAY }
                            ?.takeIf { SayCode.parse(it.text)?.who != null }
                            ?.let { say(it, interact = false) }
                        for (item in items) if (item.node.elementType != RenpyElementTypes.SAY) processList(blockStatements(item))
                        flush()
                    }
                    isTranslatable(child) -> group += child
                    else -> {
                        processList(blockStatements(child))
                        flush()
                    }
                }
            }
            flush()
        }
        processList(statements(file))
        return result
    }

    /** `voice "..."`, `voice sustain` and `nvl clear` are translated with the say line after them. */
    private fun isTranslatable(statement: PsiElement): Boolean {
        val line = statementLine(statement)
        return line == "nvl clear" || line == "voice sustain" || line.startsWith("voice ") || line.startsWith("voice\t")
    }

    /** A statement's code as `UserStatement.line` keeps it: its first line without the comment. */
    private fun statementLine(statement: PsiElement): String =
        statement.text.substringBefore('\n').replace(Regex("""\s+#[^"']*$"""), "").trim()

    private fun statements(parent: PsiElement): List<PsiElement> =
        parent.children.filter { it !is com.intellij.psi.PsiWhiteSpace && it !is com.intellij.psi.PsiComment && it.node.elementType != RenpyElementTypes.BLOCK }

    private fun blockStatements(statement: PsiElement): List<PsiElement> =
        statement.children.filter { it.node.elementType == RenpyElementTypes.BLOCK }.flatMap { statements(it) }

    private fun md5(codes: List<String>): String {
        val md = MessageDigest.getInstance("MD5")
        codes.forEach { md.update((it + "\r\n").toByteArray(Charsets.UTF_8)) }
        val digest = md.digest()
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 8)
    }
}

/** A say statement's `Say.get_code()`, and the parts of it others need. */
class SayCode(val code: String, val who: String?, val what: String, val explicitId: String?) {
    companion object {
        /** Parses a say statement's text; null for anything this cannot reproduce (monologue strings). */
        fun parse(text: String, interact: Boolean = true): SayCode? {
            val tokens = tokenize(text) ?: return null
            var i = 0
            fun peek(k: Int = 0) = tokens.getOrNull(i + k)
            val firstString = tokens.indexOfFirst { it.kind == Kind.STRING }
            if (firstString < 0) return null
            var who: String? = null
            if (firstString > 0 || tokens.drop(firstString + 1).any { it.kind == Kind.STRING } && tokens.size > firstString + 1 && isWhoString(tokens, firstString)) {
                if (firstString == 0) {
                    who = tokens[0].text; i = 1
                } else {
                    // A name, possibly dotted, or a call: everything up to the attributes.
                    val sb = StringBuilder(tokens[0].text); i = 1
                    while (peek()?.text == "." && peek(1)?.kind == Kind.WORD) { sb.append('.').append(peek(1)!!.text); i += 2 }
                    who = sb.toString()
                }
            }
            val parts = ArrayList<String>()
            if (who != null) parts += who
            fun attributes(): List<String> {
                val out = ArrayList<String>()
                while (true) {
                    val minus = peek()?.text == "-" && peek(1)?.kind in setOf(Kind.WORD, Kind.NUMBER)
                    if (minus) { out += "-" + peek(1)!!.text; i += 2; continue }
                    if (peek()?.kind == Kind.WORD || peek()?.kind == Kind.NUMBER) { out += peek()!!.text; i++; continue }
                    return out
                }
            }
            if (who != null) parts += attributes()
            if (who != null && peek()?.text == "@") {
                i++
                parts += "@"
                parts += attributes()
            }
            val whatToken = peek() ?: return null
            if (whatToken.kind != Kind.STRING) return null
            if (whatToken.triple) return null
            val what = dialogueString(whatToken.text) ?: return null
            i++
            parts += encode(what)

            var interact = interact
            var explicitId: String? = null
            var with: String? = null
            var arguments: String? = null
            while (i < tokens.size) {
                val t = tokens[i]
                when {
                    t.kind == Kind.WORD && t.text == "nointeract" -> { interact = false; i++ }
                    t.kind == Kind.WORD && t.text == "with" -> {
                        with = tokens.drop(i + 1).joinToString("") { it.source }.trim(); i = tokens.size
                    }
                    t.kind == Kind.WORD && t.text == "id" -> { explicitId = tokens.getOrNull(i + 1)?.text; i += 2 }
                    t.kind == Kind.GROUP && t.text.startsWith("(") -> { arguments = argumentsCode(t.text); i++ }
                    else -> i++
                }
            }
            if (!interact) parts += "nointeract"
            if (explicitId != null) { parts += "id"; parts += explicitId }
            if (arguments != null) parts += arguments
            if (with != null) { parts += "with"; parts += with }
            return SayCode(parts.joinToString(" "), who, what, explicitId)
        }

        /** `"Eileen" "Hello"`: a string is the speaker when another string follows it (after attributes). */
        private fun isWhoString(tokens: List<Token>, first: Int): Boolean {
            var k = first + 1
            while (k < tokens.size && (tokens[k].kind == Kind.WORD || tokens[k].text == "-" || tokens[k].text == "@" || tokens[k].kind == Kind.NUMBER)) {
                if (tokens[k].kind == Kind.WORD && tokens[k].text in setOf("with", "id", "nointeract")) return false
                k++
            }
            return k < tokens.size && tokens[k].kind == Kind.STRING
        }

        /** What `Lexer.string()` makes of a string literal: whitespace collapsed, escapes expanded. */
        fun dialogueString(literal: String): String? {
            var s = literal
            val raw = s.startsWith("r")
            if (raw) s = s.substring(1)
            if (s.length < 2) return null
            s = s.substring(1, s.length - 1)
            if (raw) return s
            s = s.replace(Regex("[ \n]+"), " ")
            return Regex("""\\(u([0-9a-fA-F]{1,4})|.)""").replace(s) { m ->
                val c = m.groupValues[1]
                when {
                    c == "{" -> "{{"
                    c == "[" -> "[["
                    c == "%" -> "%%"
                    c == "n" -> "\n"
                    c.startsWith("u") && m.groupValues[2].isNotEmpty() -> String(Character.toChars(m.groupValues[2].toInt(16)))
                    else -> c
                }
            }
        }

        /** `renpy.translation.encode_say_string`. */
        fun encode(s: String): String {
            var r = s.replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"")
            r = Regex("(?<= ) ").replace(r, "\\\\ ")
            return "\"" + r + "\""
        }

        /** `ArgumentInfo.get_code()`: the arguments re-joined with ", " and `k=v`. */
        private fun argumentsCode(group: String): String {
            val inner = group.substring(1, group.length - 1)
            val args = ArrayList<String>()
            var depth = 0
            var quote: Char? = null
            val cur = StringBuilder()
            var k = 0
            while (k < inner.length) {
                val c = inner[k]
                if (quote != null) {
                    cur.append(c)
                    if (c == '\\' && k + 1 < inner.length) { cur.append(inner[k + 1]); k += 2; continue }
                    if (c == quote) quote = null
                } else when (c) {
                    '"', '\'' -> { quote = c; cur.append(c) }
                    '(', '[', '{' -> { depth++; cur.append(c) }
                    ')', ']', '}' -> { depth--; cur.append(c) }
                    ',' -> if (depth == 0) { args += cur.toString(); cur.clear() } else cur.append(c)
                    else -> cur.append(c)
                }
                k++
            }
            if (cur.isNotBlank()) args += cur.toString()
            return "(" + args.map { a ->
                val t = a.trim().replace(Regex("\\s+"), " ")
                val kw = Regex("""^([A-Za-z_][A-Za-z_0-9]*)\s*=(?!=)\s*(.*)$""").find(t)
                if (kw != null && !t.startsWith("*")) kw.groupValues[1] + "=" + kw.groupValues[2] else t
            }.joinToString(", ") + ")"
        }

        private enum class Kind { WORD, NUMBER, STRING, OP, GROUP }

        private class Token(val kind: Kind, val text: String, val source: String, val triple: Boolean = false)

        private fun tokenize(text: String): List<Token>? {
            val out = ArrayList<Token>()
            var k = 0
            while (k < text.length) {
                val c = text[k]
                val start = k
                when {
                    c == '#' -> { while (k < text.length && text[k] != '\n') k++ }
                    c.isWhitespace() || c == '\\' && text.getOrNull(k + 1) == '\n' -> k++
                    c == '"' || c == '\'' || c == '`' || (c == 'r' && text.getOrNull(k + 1).let { it == '"' || it == '\'' || it == '`' }) -> {
                        if (c == 'r') k++
                        val q = text[k]
                        val triple = text.startsWith("$q$q$q", k)
                        if (triple) {
                            val end = text.indexOf("$q$q$q", k + 3)
                            if (end < 0) return null
                            k = end + 3
                        } else {
                            k++
                            while (k < text.length && text[k] != q) { if (text[k] == '\\') k++; k++ }
                            if (k >= text.length) return null
                            k++
                        }
                        out += Token(Kind.STRING, text.substring(start, k), text.substring(start, k), triple)
                    }
                    c.isLetter() || c == '_' -> {
                        while (k < text.length && (text[k].isLetterOrDigit() || text[k] == '_')) k++
                        out += Token(Kind.WORD, text.substring(start, k), text.substring(start, k))
                    }
                    c.isDigit() -> {
                        while (k < text.length && (text[k].isLetterOrDigit() || text[k] == '_' || text[k] == '.')) k++
                        out += Token(Kind.NUMBER, text.substring(start, k), text.substring(start, k))
                    }
                    c == '(' || c == '[' || c == '{' -> {
                        var depth = 0
                        var quote: Char? = null
                        while (k < text.length) {
                            val d = text[k]
                            if (quote != null) {
                                if (d == '\\') k++ else if (d == quote) quote = null
                            } else if (d == '"' || d == '\'') quote = d
                            else if (d == '(' || d == '[' || d == '{') depth++
                            else if (d == ')' || d == ']' || d == '}') { depth--; if (depth == 0) { k++; break } }
                            k++
                        }
                        out += Token(Kind.GROUP, text.substring(start, k), text.substring(start, k))
                    }
                    else -> {
                        k++
                        out += Token(Kind.OP, c.toString(), c.toString())
                    }
                }
                // Keep the whitespace before a token in its source, for `with` expressions.
                if (out.isNotEmpty() && out.last().source == text.substring(start, k) && start > 0 && text[start - 1] == ' ') {
                    val t = out.removeAt(out.size - 1)
                    out += Token(t.kind, t.text, " " + t.source, t.triple)
                }
            }
            return out
        }
    }
}
