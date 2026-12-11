package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyFile
import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.psi.PsiDocumentManager

/**
 * Re-indents a script so that every block is four spaces deeper than the one holding it, the
 * Ren'Py convention, without changing how Ren'Py reads it. Lines are grouped as
 * `renpy.lexer.list_logical_lines` and `group_logical_lines` do: a logical line continues inside
 * brackets, strings and after a `\`; comment-only and blank lines belong to no block; a dedent must
 * come back to an enclosing block's indentation. Tabs count to Python's tab stops of eight.
 */
object RenpyIndentation {
    sealed class Result {
        class Normalized(val text: String) : Result()

        /** Ren'Py would not read the file either: [line] (0-based) is the first problem. */
        class Problem(val line: Int, val message: String) : Result()
    }

    private enum class LineKind { STATEMENT, CONTINUATION, IN_STRING, BLANK, COMMENT }

    private class Line(val start: Int, val end: Int, val kind: LineKind, val indent: Int, val indentChars: Int)

    fun normalize(source: String, step: Int = 4): Result {
        val lines = scan(source) ?: return Result.Problem(0, "A string or bracket is never closed")
        // The new indentation of each line; null leaves the line as it is.
        val indents = arrayOfNulls<Int>(lines.size)
        // Ren'Py's block stack of indentations; a block's new indentation is its depth times [step].
        val stack = arrayListOf(0)
        var delta = 0
        var seenStatement = false
        // Comment lines wait for the next statement, whose block they most likely belong to.
        val pendingComments = ArrayList<Int>()
        fun newIndentFor(width: Int): Int? = stack.indexOf(width).takeIf { it >= 0 }?.let { it * step }

        for ((index, line) in lines.withIndex()) {
            when (line.kind) {
                LineKind.BLANK -> indents[index] = 0
                LineKind.COMMENT -> pendingComments += index
                LineKind.IN_STRING -> {}
                LineKind.CONTINUATION -> indents[index] = (line.indent + delta).coerceAtLeast(0)
                LineKind.STATEMENT -> {
                    val width = line.indent
                    if (!seenStatement && width > 0) return Result.Problem(index, "Unexpected indentation at start of file")
                    seenStatement = true
                    if (width > stack.last()) {
                        stack += width
                    } else if (width < stack.last()) {
                        while (stack.last() > width) stack.removeAt(stack.lastIndex)
                        if (stack.last() != width) return Result.Problem(index, "Unindent does not match any outer indentation level")
                    }
                    val indent = (stack.size - 1) * step
                    delta = indent - width
                    for (c in pendingComments) {
                        // At the statement's column it follows the statement; at another block's column, that block.
                        val w = lines[c].indent
                        indents[c] = if (w == width) indent else newIndentFor(w) ?: indent
                    }
                    pendingComments.clear()
                    indents[index] = indent
                }
            }
        }
        for (c in pendingComments) indents[c] = newIndentFor(lines[c].indent) ?: lines[c].indent

        val out = StringBuilder(source.length)
        if (source.startsWith("\uFEFF")) out.append('\uFEFF')
        for ((index, line) in lines.withIndex()) {
            val indent = indents[index]
            if (indent == null) {
                out.append(source, line.start, line.end)
            } else if (line.kind == LineKind.BLANK) {
                // Whitespace-only lines become empty.
            } else {
                repeat(indent) { out.append(' ') }
                out.append(source, line.start + line.indentChars, line.end)
            }
            if (line.end < source.length) out.append('\n')
        }
        return Result.Normalized(out.toString())
    }

    /** Splits [source] into physical lines and says what each is to Ren'Py; null if a string or bracket never ends. */
    private fun scan(source: String): List<Line>? {
        val result = ArrayList<Line>()
        var i = 0
        var depth = 0
        var stringQuote: String? = null
        var backslash = false
        var lineStart = 0
        var first = true
        while (lineStart <= source.length) {
            var end = source.indexOf('\n', lineStart).let { if (it < 0) source.length else it }
            val startsInString = stringQuote != null
            val continued = depth > 0 || backslash
            // Indentation width with tab stops of eight; spaces and tabs only.
            var width = 0
            var chars = 0
            var p = lineStart
            if (first && source.startsWith("﻿")) p++
            val bom = p - lineStart
            while (p < end && (source[p] == ' ' || source[p] == '\t')) {
                width = if (source[p] == '\t') (width / 8 + 1) * 8 else width + 1
                p++
            }
            chars = p - lineStart - bom
            val restBlank = p >= end || source[p] == '\r'
            val kind = when {
                startsInString -> LineKind.IN_STRING
                continued -> LineKind.CONTINUATION
                restBlank -> LineKind.BLANK
                source[p] == '#' -> LineKind.COMMENT
                else -> LineKind.STATEMENT
            }
            // Scan the line's content for strings, brackets and comments.
            backslash = false
            i = if (startsInString) lineStart else p
            while (i < end) {
                val c = source[i]
                val q = stringQuote
                if (q != null) {
                    if (c == '\\') { if (i + 1 >= end) { break }; i += 2; continue }
                    if (source.startsWith(q, i)) { stringQuote = null; i += q.length; continue }
                    i++
                    continue
                }
                when (c) {
                    '#' -> { i = end; continue }
                    '"', '\'', '`' -> {
                        val triple = source.startsWith("$c$c$c", i)
                        stringQuote = if (triple) "$c$c$c" else "$c"
                        i += stringQuote!!.length
                        continue
                    }
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> if (depth > 0) depth--
                    '\\' -> if (i + 1 >= end || (i + 2 == end && source[i + 1] == '\r')) backslash = true
                }
                i++
            }
            // A one-quote string does not end at the line's end in Ren'Py either: it goes on.
            result += Line(lineStart + bom, end, kind, width, chars)
            first = false
            if (end >= source.length) break
            lineStart = end + 1
        }
        if (stringQuote != null || depth > 0) return null
        return result
    }
}

/** Code | Normalize Ren'Py Indentation: four spaces a block, everywhere in the file. */
class RenpyNormalizeIndentationAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.getData(CommonDataKeys.PSI_FILE) is RenpyFile && e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) as? RenpyFile ?: return
        val document = editor.document
        when (val result = RenpyIndentation.normalize(document.text)) {
            is RenpyIndentation.Result.Problem -> {
                editor.caretModel.moveToOffset(document.getLineStartOffset(result.line.coerceIn(0, document.lineCount - 1)))
                HintManager.getInstance().showErrorHint(editor, "${result.message}: the file is left as it is")
            }
            is RenpyIndentation.Result.Normalized -> {
                if (result.text == document.text) {
                    HintManager.getInstance().showInformationHint(editor, "Indentation is already normalized")
                    return
                }
                WriteCommandAction.runWriteCommandAction(project, "Normalize Ren'Py Indentation", null, {
                    document.setText(result.text)
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }, file)
            }
        }
    }
}
