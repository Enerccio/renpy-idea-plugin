package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil

/** Folds every indented block (from the end of its header line) and multi-line strings. */
class RenpyFoldingBuilder : FoldingBuilderEx(), DumbAware {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val result = mutableListOf<FoldingDescriptor>()
        root.accept(object : com.intellij.psi.PsiRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                val node = element.node
                when (node.elementType) {
                    RenpyElementTypes.BLOCK -> blockRange(node)?.let { result += FoldingDescriptor(node, it) }
                    RenpyTokenTypes.STRING -> if (element.textContains('\n') && element.textLength > 2) {
                        result += FoldingDescriptor(node, element.textRange)
                    }
                }
                super.visitElement(element)
            }
        })
        return result.toTypedArray()
    }

    /** From the header's trailing `:` to the last non-blank character of the block. */
    private fun blockRange(block: ASTNode): TextRange? {
        var prev = block.treePrev
        while (prev != null && (prev.elementType == TokenType.WHITE_SPACE || prev.elementType == RenpyTokenTypes.COMMENT)) prev = prev.treePrev
        val start = prev?.textRange?.endOffset ?: return null
        var last: PsiElement? = PsiTreeUtil.lastChild(block.psi)
        while (last != null && last.node.elementType == TokenType.WHITE_SPACE) last = PsiTreeUtil.prevLeaf(last)
        val end = last?.textRange?.endOffset ?: return null
        return if (end > start) TextRange(start, end) else null
    }

    override fun getPlaceholderText(node: ASTNode): String =
        if (node.elementType == RenpyTokenTypes.STRING) "\"...\"" else " ..."

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false
}
