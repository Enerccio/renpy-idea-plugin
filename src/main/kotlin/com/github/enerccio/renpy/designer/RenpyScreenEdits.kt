package com.github.enerccio.renpy.designer

/**
 * The changes the designer makes to a script, as the smallest replacement of its text: the code
 * stays the source of truth, and an edit reads as if typed (one undo step, nothing else moved).
 * Lines are 1-based, as Ren'Py reports them. A function returns null when it cannot make the change
 * safely (the value spans lines, or is not where Ren'Py said); the caller says so instead.
 */
object RenpyScreenEdits {
    /** Replace [start] until [end] of the text with [text]. */
    data class Edit(val start: Int, val end: Int, val text: String)

    /** Sets property [name], whose value [old] is on [line], to [value]. */
    fun setProperty(text: CharSequence, line: Int, name: String, old: String, value: String): Edit? {
        if (value.isBlank() || value.contains('\n')) return null
        val at = find(text, line, name, old) ?: return null
        return Edit(at.valueStart, at.valueStart + old.length, value.trim())
    }

    /** Removes property [name] (value [old], on [line]); the whole line if nothing else is on it. */
    fun removeProperty(text: CharSequence, line: Int, name: String, old: String): Edit? {
        val at = find(text, line, name, old) ?: return null
        val (lineStart, lineEnd) = lineRange(text, line) ?: return null
        val code = text.subSequence(lineStart, codeEnd(text, lineStart, lineEnd)).toString()
        val rest = code.substring(0, at.nameStart - lineStart) + code.substring(at.valueStart + old.length - lineStart)
        if (rest.isBlank()) {
            // Only this property was on the line: the line goes, with its line break.
            val end = if (lineEnd < text.length) lineEnd + 1 else lineEnd
            val start = if (end == lineEnd && lineStart > 0) lineStart - 1 else lineStart
            return Edit(start, end, "")
        }
        // The property and the spaces before it (or after it, when it starts the line's code).
        var start = at.nameStart
        var end = at.valueStart + old.length
        while (start > lineStart && text[start - 1] == ' ') start--
        if (start == lineStart || text.subSequence(lineStart, start).isBlank()) {
            start = at.nameStart
            while (end < lineEnd && text[end] == ' ') end++
        }
        return Edit(start, end, "")
    }

    /**
     * Adds `name value` to the statement on [line]: on a line of its own at the start of its block
     * when the statement has one (`vbox:`), else at the end of the statement's line.
     */
    fun addProperty(text: CharSequence, line: Int, name: String, value: String): Edit? = addProperties(text, line, listOf(name to value))

    /** [addProperty] for several properties at once, written together (`xoffset 4 yoffset -2`). */
    fun addProperties(text: CharSequence, line: Int, properties: List<Pair<String, String>>): Edit? {
        if (properties.isEmpty()) return null
        for ((name, value) in properties) {
            if (name.isBlank() || value.isBlank() || value.contains('\n') || !name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) return null
        }
        val (lineStart, lineEnd) = lineRange(text, line) ?: return null
        val codeEnd = codeEnd(text, lineStart, lineEnd)
        var end = codeEnd
        while (end > lineStart && text[end - 1].isWhitespace()) end--
        val code = text.subSequence(lineStart, end).toString()
        val property = properties.joinToString(" ") { (name, value) -> "$name ${value.trim()}" }
        if (!code.endsWith(":")) return Edit(end, end, " $property")
        val indent = indentOf(code)
        val inner = blockIndent(text, line, indent) ?: (indent + "    ")
        val insertAt = if (lineEnd < text.length) lineEnd + 1 else lineEnd
        val prefix = if (lineEnd < text.length) "" else "\n"
        return Edit(insertAt, insertAt, "$prefix$inner$property\n")
    }

    private class Found(val nameStart: Int, val valueStart: Int)

    /** Where `name <old>` is in the code of [line]. */
    private fun find(text: CharSequence, line: Int, name: String, old: String): Found? {
        if (old.contains('\n')) return null
        val (lineStart, lineEnd) = lineRange(text, line) ?: return null
        val end = codeEnd(text, lineStart, lineEnd)
        val code = text.subSequence(lineStart, end).toString()
        val pattern = Regex("(?<![A-Za-z0-9_.])" + Regex.escape(name) + "[ \\t]+")
        val quoted = quoted(code)
        for (m in pattern.findAll(code)) {
            if (quoted[m.range.first]) continue
            if (code.startsWith(old, m.range.last + 1)) {
                val after = m.range.last + 1 + old.length
                // The value must end there (not be the start of a longer one).
                if (after == code.length || !(code[after].isLetterOrDigit() || code[after] == '_' || code[after] == '.' || code[after] == '(')) {
                    return Found(lineStart + m.range.first, lineStart + m.range.last + 1)
                }
            }
        }
        return null
    }

    /** Which characters of [code] are inside a string literal (its quotes included). */
    private fun quoted(code: String): BooleanArray {
        val rv = BooleanArray(code.length)
        var quote: Char? = null
        var i = 0
        while (i < code.length) {
            val c = code[i]
            if (quote == null) {
                if (c == '"' || c == '\'' || c == '`') {
                    quote = c
                    rv[i] = true
                }
            } else {
                rv[i] = true
                if (c == '\\' && i + 1 < code.length) {
                    rv[i + 1] = true
                    i++
                } else if (c == quote) {
                    quote = null
                }
            }
            i++
        }
        return rv
    }

    /** Start and end (before the line break) of 1-based [line]. */
    fun lineRange(text: CharSequence, line: Int): Pair<Int, Int>? {
        if (line < 1) return null
        var start = 0
        var current = 1
        while (current < line) {
            val nl = indexOf(text, '\n', start)
            if (nl < 0) return null
            start = nl + 1
            current++
        }
        val nl = indexOf(text, '\n', start)
        var end = if (nl < 0) text.length else nl
        if (end > start && text[end - 1] == '\r') end--
        return start to end
    }

    private fun indexOf(text: CharSequence, c: Char, from: Int): Int {
        for (i in from until text.length) if (text[i] == c) return i
        return -1
    }

    /** Where the line's code ends: at a `#` that starts a comment (not one inside a string). */
    private fun codeEnd(text: CharSequence, start: Int, end: Int): Int {
        var quote: Char? = null
        var i = start
        while (i < end) {
            val c = text[i]
            when {
                quote != null && c == '\\' -> i++
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'' || c == '`') -> quote = c
                quote == null && c == '#' -> return i
            }
            i++
        }
        return end
    }

    private fun indentOf(code: String): String = code.takeWhile { it == ' ' || it == '\t' }

    /** The indentation of the first line of the block after [header] that is deeper than [headerIndent]. */
    private fun blockIndent(text: CharSequence, header: Int, headerIndent: String): String? {
        var line = header + 1
        while (true) {
            val (s, e) = lineRange(text, line) ?: return null
            val code = text.subSequence(s, e).toString()
            if (code.isNotBlank() && !code.trimStart().startsWith("#")) {
                val indent = indentOf(code)
                return if (indent.length > headerIndent.length) indent else null
            }
            line++
        }
    }

    /**
     * Inserts [snippet] (lines indented as one statement, relative to it) as a child of the
     * statement on [container]: before the child on [before] when given, else after the container's
     * last line. A container written without a block (`vbox xalign 0.5`) gets a `:` first.
     */
    fun insertChild(text: CharSequence, container: Int, before: Int?, snippet: List<String>): List<Edit>? {
        if (snippet.isEmpty()) return null
        val (headerStart, headerEnd) = lineRange(text, container) ?: return null
        val headerCode = text.subSequence(headerStart, codeEnd(text, headerStart, headerEnd)).toString().trimEnd()
        val headerIndent = indentOf(headerCode)
        fun block(indent: String) = snippet.joinToString("") { line -> if (line.isBlank()) "\n" else indent + line + "\n" }

        // `has vbox`: what follows it in its parent's block is the box's.
        val has = headerCode.trimStart().startsWith("has ")
        if (before != null) {
            val (s, e) = lineRange(text, before) ?: return null
            val indent = indentOf(text.subSequence(s, e).toString())
            if (if (has) indent != headerIndent else indent.length <= headerIndent.length) return null
            return listOf(Edit(s, s, block(indent)))
        }
        if (has) {
            val last = lastBlockLine(text, container, headerIndent.dropLast(1)) ?: container
            val (_, lastEnd) = lineRange(text, last)!!
            val insertAt = if (lastEnd < text.length) lastEnd + 1 else lastEnd
            return listOf(Edit(insertAt, insertAt, (if (lastEnd < text.length) "" else "\n") + block(headerIndent)))
        }
        val last = lastBlockLine(text, container, headerIndent)
        if (last == null) {
            val indent = headerIndent + "    "
            val insertAt = if (headerEnd < text.length) headerEnd + 1 else headerEnd
            val prefix = if (headerEnd < text.length) "" else "\n"
            val edits = mutableListOf(Edit(insertAt, insertAt, prefix + block(indent)))
            if (!headerCode.endsWith(":")) {
                val colonAt = headerStart + headerCode.length
                edits += Edit(colonAt, colonAt, ":")
            }
            return edits.sortedByDescending { it.start }
        }
        val indent = blockIndent(text, container, headerIndent) ?: return null
        val (_, lastEnd) = lineRange(text, last)!!
        val insertAt = if (lastEnd < text.length) lastEnd + 1 else lastEnd
        val prefix = if (lastEnd < text.length) "" else "\n"
        return listOf(Edit(insertAt, insertAt, prefix + block(indent)))
    }

    /** The last non-blank line of the block under [header] (null if it has none). */
    private fun lastBlockLine(text: CharSequence, header: Int, headerIndent: String): Int? {
        var line = header + 1
        var last: Int? = null
        while (true) {
            val (s, e) = lineRange(text, line) ?: return last
            val code = text.subSequence(s, e).toString()
            if (code.isNotBlank()) {
                if (indentOf(code).length <= headerIndent.length && !code.trimStart().startsWith("#")) return last
                if (!code.trimStart().startsWith("#")) last = line
            }
            line++
        }
    }

    /** Applies [edits] (any order, not overlapping) to [text]. */
    private val HOTSPOT = Regex("""^[ \t]*(?:hotspot|hotbar)[ \t]*\([ \t]*(-?\d+)[ \t]*,[ \t]*(-?\d+)[ \t]*,[ \t]*(-?\d+)[ \t]*,[ \t]*(-?\d+)[ \t]*\)""")

    /** The rectangle (x, y, width, height) of the `hotspot` or `hotbar` on [line], written as four whole numbers. */
    fun hotspot(text: CharSequence, line: Int): List<Int>? {
        val (start, end) = lineRange(text, line) ?: return null
        val m = HOTSPOT.find(text.subSequence(start, end)) ?: return null
        return (1..4).map { m.groupValues[it].toInt() }
    }

    /** Sets the rectangle of the `hotspot` or `hotbar` on [line] (see [hotspot]). */
    fun setHotspot(text: CharSequence, line: Int, rect: List<Int>): Edit? {
        val (start, end) = lineRange(text, line) ?: return null
        val m = HOTSPOT.find(text.subSequence(start, end)) ?: return null
        val open = start + m.value.indexOf('(')
        return Edit(open, start + m.range.last + 1, rect.joinToString(", ", "(", ")"))
    }

    fun applyAll(text: String, edits: List<Edit>): String {
        var rv = text
        for (e in edits.sortedByDescending { it.start }) rv = rv.substring(0, e.start) + e.text + rv.substring(e.end)
        return rv
    }
}
