package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyFile
import com.intellij.codeInsight.editorActions.BackspaceHandlerDelegate
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiFile

/**
 * Backspace in a line's indentation goes back a whole level: to the indentation of the block
 * that holds the line (the nearest line above that is indented less), not one space at a time.
 */
class RenpyBackspaceHandler : BackspaceHandlerDelegate() {
    /** Where the indentation should end after this Backspace, as a column; null to leave it alone. */
    private var target: Int? = null

    override fun beforeCharDeleted(c: Char, file: PsiFile, editor: Editor) {
        target = null
        if (file !is RenpyFile || c != ' ' || editor.selectionModel.hasSelection() || editor.caretModel.caretCount > 1) return
        val document = editor.document
        val caret = editor.caretModel.offset
        val line = document.getLineNumber(caret)
        val lineStart = document.getLineStartOffset(line)
        val column = caret - lineStart
        if (column <= 1) return
        // Only within the indentation, made of spaces.
        if (document.charsSequence.subSequence(lineStart, caret).any { it != ' ' }) return
        target = enclosingIndent(document, line, column)
    }

    override fun charDeleted(c: Char, file: PsiFile, editor: Editor): Boolean {
        val wanted = target ?: return false
        target = null
        val document = editor.document
        val caret = editor.caretModel.offset
        val lineStart = document.getLineStartOffset(document.getLineNumber(caret))
        if (caret - lineStart <= wanted) return false
        document.deleteString(lineStart + wanted, caret)
        editor.caretModel.moveToOffset(lineStart + wanted)
        return true
    }

    companion object {
        /** The indentation of the nearest non-blank line above [line] that is indented less than [column]. */
        fun enclosingIndent(document: Document, line: Int, column: Int): Int {
            val text = document.charsSequence
            var l = line - 1
            while (l >= 0) {
                val start = document.getLineStartOffset(l)
                val end = document.getLineEndOffset(l)
                val content = text.subSequence(start, end)
                if (content.isNotBlank()) {
                    val indent = content.indexOfFirst { it != ' ' && it != '\t' }
                    if (indent < column) return indent
                }
                l--
            }
            return 0
        }
    }
}
