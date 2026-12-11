package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.intellij.codeInsight.intention.impl.BaseIntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType

/**
 * Tab characters outside strings and comments: Ren'Py refuses to load the file ("Tab character is
 * not allowed in Ren'Py scripts.").
 */
class RenpyTabAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val type = element.node.elementType
        if (type != TokenType.WHITE_SPACE && type != RenpyTokenTypes.WHITE_SPACE) return
        val text = element.text
        var i = text.indexOf('\t')
        while (i >= 0) {
            var end = i
            while (end < text.length && text[end] == '\t') end++
            val start = element.textRange.startOffset
            holder.newAnnotation(HighlightSeverity.ERROR, "Tab character is not allowed in Ren'Py scripts")
                .range(TextRange(start + i, start + end))
                .withFix(ReplaceTabsFix())
                .create()
            i = text.indexOf('\t', end)
        }
    }
}

/**
 * Replaces the file's tabs outside strings and comments with spaces: an indentation of tabs only
 * becomes four spaces a tab, anything else is expanded to Python's tab stops of eight, which
 * keeps the blocks as they were read.
 */
class ReplaceTabsFix : BaseIntentionAction() {
    override fun getFamilyName() = "Replace tabs with spaces"
    override fun getText() = "Replace tabs with spaces in this file"
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = file != null

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        file ?: return
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return
        PsiDocumentManager.getInstance(project).commitDocument(document)
        val ranges = mutableListOf<TextRange>()
        var leaf: PsiElement? = com.intellij.psi.util.PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            val type = leaf.node.elementType
            if ((type == TokenType.WHITE_SPACE || type == RenpyTokenTypes.WHITE_SPACE) && leaf.text.contains('\t')) ranges += leaf.textRange
            leaf = com.intellij.psi.util.PsiTreeUtil.nextLeaf(leaf!!)
        }
        val text = document.charsSequence
        for (range in ranges.asReversed()) {
            val lineStart = document.getLineStartOffset(document.getLineNumber(range.startOffset))
            val replaced = StringBuilder()
            // The column at the start of the range, so tab stops line up.
            var column = range.startOffset - lineStart
            var leading = text.subSequence(lineStart, range.startOffset).isBlank()
            for (c in text.subSequence(range.startOffset, range.endOffset)) {
                when (c) {
                    '\t' -> {
                        val width = if (leading && tabsOnlyIndent(text, range.startOffset)) 4 else 8 - column % 8
                        replaced.append(" ".repeat(width)); column += width
                    }
                    '\n' -> { replaced.append(c); column = 0; leading = true }
                    else -> { replaced.append(c); column++ }
                }
            }
            document.replaceString(range.startOffset, range.endOffset, replaced)
        }
        PsiDocumentManager.getInstance(project).commitDocument(document)
    }

    /** Whether the indentation of the line holding [offset] is made of tabs only. */
    private fun tabsOnlyIndent(text: CharSequence, offset: Int): Boolean {
        var start = offset
        while (start > 0 && text[start - 1] != '\n') start--
        var i = start
        while (i < text.length && text[i] == '\t') i++
        return i < text.length && text[i] != ' '
    }
}
