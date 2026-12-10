package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyFile
import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegate.Result
import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegateAdapter
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiFile

/**
 * Keeps the previous line's indentation on Enter, and indents one more level (4 spaces, the
 * Ren'Py convention) after a line ending in `:`.
 */
class RenpyEnterHandler : EnterHandlerDelegateAdapter() {
    override fun postProcessEnter(file: PsiFile, editor: Editor, dataContext: DataContext): Result {
        if (file !is RenpyFile) return Result.Continue
        val document = editor.document
        val caret = editor.caretModel.offset
        val line = document.getLineNumber(caret)
        if (line == 0) return Result.Continue
        val text = document.charsSequence

        // The nearest non-blank line above decides the indent.
        var prevLine = line - 1
        while (prevLine > 0 && text.subSequence(document.getLineStartOffset(prevLine), document.getLineEndOffset(prevLine)).isBlank()) prevLine--
        val prevStart = document.getLineStartOffset(prevLine)
        val prevText = text.subSequence(prevStart, document.getLineEndOffset(prevLine)).toString()
        val baseIndent = prevText.takeWhile { it == ' ' || it == '\t' }
        val opensBlock = stripComment(prevText).trimEnd().endsWith(":")
        val wanted = if (opensBlock) "$baseIndent    " else baseIndent

        val lineStart = document.getLineStartOffset(line)
        var wsEnd = lineStart
        while (wsEnd < document.textLength && (text[wsEnd] == ' ' || text[wsEnd] == '\t')) wsEnd++
        if (text.subSequence(lineStart, wsEnd).toString() != wanted) {
            document.replaceString(lineStart, wsEnd, wanted)
            editor.caretModel.moveToOffset(lineStart + wanted.length + (caret - wsEnd).coerceAtLeast(0))
        }
        return Result.Continue
    }

    /** Drops a trailing `# comment` that is not inside a string. */
    private fun stripComment(line: String): String {
        var quote: Char? = null
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quote != null && c == '\\' -> i++
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'' || c == '`') -> quote = c
                quote == null && c == '#' -> return line.substring(0, i)
            }
            i++
        }
        return line
    }
}
