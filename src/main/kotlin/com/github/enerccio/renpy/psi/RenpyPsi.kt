package com.github.enerccio.renpy.psi

import com.github.enerccio.renpy.lang.RenpyFile
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.resolve.RenpyReference
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiReference
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil

/** Any statement or structural element without a more specific class. */
open class RenpyStatement(node: ASTNode) : ASTWrapperPsiElement(node)

/** The name part of a declaration (`start`, `.local`, `eileen happy`, `audio.theme`). */
class RenpyNameElement(node: ASTNode) : ASTWrapperPsiElement(node)

/** A use of a name: `jump x`, `show eileen happy`, `e "..."`, `use x`, `at left`, `with dissolve`. */
class RenpyReferenceElement(node: ASTNode) : ASTWrapperPsiElement(node) {
    val kind: RenpyRefKind get() = (node.elementType as RenpyReferenceElementType).kind

    /** The referenced name with whitespace normalized (image references keep single spaces). */
    val refName: String get() = RenpyPsiUtil.nameText(this)

    override fun getReference(): PsiReference = RenpyReference(this, TextRange(0, textLength))
    override fun getReferences(): Array<PsiReference> = arrayOf(reference)
}

object RenpyPsiUtil {
    /** Joins a name's tokens, collapsing any whitespace inside it to a single space. */
    fun nameText(element: PsiElement): String {
        val sb = StringBuilder()
        var leaf = PsiTreeUtil.firstChild(element)
        val end = element.textRange.endOffset
        while (leaf != null && leaf.textRange.startOffset < end) {
            val type = leaf.node.elementType
            if (type == TokenType.WHITE_SPACE || type == RenpyTokenTypes.COMMENT) {
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            } else if (leaf.firstChild == null) {
                sb.append(leaf.text)
            }
            leaf = PsiTreeUtil.nextLeaf(leaf) ?: break
        }
        return sb.toString().trim()
    }

    /** Labels that set the global label (`label x`, `menu x`; not `call … from x`), in file order. */
    private fun labelsOf(file: com.intellij.psi.PsiFile): List<RenpyDeclaration> =
        PsiTreeUtil.findChildrenOfType(file, RenpyDeclaration::class.java)
            .filter { it.kind == RenpyDeclKind.LABEL && it.parent?.node?.elementType != RenpyElementTypes.CALL }

    /** The global label in effect at [offset]: the last non-local label that starts before it. */
    fun globalLabelAt(file: com.intellij.psi.PsiFile, offset: Int): String? {
        var current: String? = null
        for (label in labelsOf(file)) {
            if (label.textRange.startOffset > offset) break
            val name = label.nameIdentifier?.let { nameText(it) } ?: continue
            if (!name.startsWith(".")) current = name.substringBefore('.')
        }
        return current
    }

    /** `label .local` → `<global>.local`; other names unchanged. */
    fun fullLabelName(context: PsiElement, name: String): String {
        if (!name.startsWith(".")) return name
        val global = globalLabelAt(context.containingFile, context.textRange.startOffset) ?: return name.removePrefix(".")
        return global + name
    }

    /** `init python in mystore:` → `mystore.`; otherwise empty (the default store). */
    fun storePrefix(element: PsiElement): String {
        var parent = element.parent
        while (parent != null && parent !is RenpyFile) {
            val type = parent.node.elementType
            if (type == RenpyElementTypes.PYTHON || type == RenpyElementTypes.INIT) {
                var child = parent.firstChild
                while (child != null && child.node.elementType != RenpyElementTypes.BLOCK) {
                    if (child.text == "in") {
                        val next = PsiTreeUtil.skipWhitespacesAndCommentsForward(child)
                        if (next != null && next.node.elementType == RenpyTokenTypes.IDENTIFIER) {
                            return if (next.text == "store") "" else next.text + "."
                        }
                    }
                    child = child.nextSibling
                }
            }
            parent = parent.parent
        }
        return ""
    }
}

object RenpyElementFactory {
    fun createFile(project: Project, text: String): RenpyFile =
        PsiFileFactory.getInstance(project).createFileFromText("dummy.rpy", RenpyFileType, text) as RenpyFile

    /** A NAME element for a declaration. */
    fun createName(project: Project, name: String): PsiElement {
        val file = createFile(project, "label $name:\n    return\n")
        return PsiTreeUtil.findChildOfType(file, RenpyNameElement::class.java)
            ?: throw IllegalArgumentException("Not a valid name: $name")
    }

    /** A reference element of the same kind, holding [name]. */
    fun createReference(project: Project, kind: RenpyRefKind, name: String): RenpyReferenceElement {
        val text = when (kind) {
            RenpyRefKind.LABEL -> "label x:\n    jump $name\n"
            RenpyRefKind.SCREEN -> "label x:\n    call screen $name\n"
            RenpyRefKind.IMAGE -> "label x:\n    show $name\n"
            RenpyRefKind.CHARACTER -> "label x:\n    $name \"\"\n"
            RenpyRefKind.TRANSFORM -> "label x:\n    show y at $name\n"
            RenpyRefKind.TRANSITION -> "label x:\n    with $name\n"
            RenpyRefKind.STYLE -> "style x is $name\n"
        }
        return PsiTreeUtil.findChildrenOfType(createFile(project, text), RenpyReferenceElement::class.java)
            .first { it.kind == kind }
    }
}
