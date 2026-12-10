package com.github.enerccio.renpy.completion

import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace

/** The language a block's statements are written in, as the parser decides it. */
enum class RenpyContext { SCRIPT, MENU, SCREEN, ATL, STYLE, PYTHON, GENERIC }

/** Works out the context of a statement from the statements that own its blocks. */
object RenpyContexts {
    /** The context [statement] is written in. */
    fun contextOf(statement: PsiElement): RenpyContext {
        val block = statement.parent
        if (block == null || block is PsiFile || block.node.elementType != RenpyElementTypes.BLOCK) return RenpyContext.SCRIPT
        val owner = block.parent ?: return RenpyContext.SCRIPT
        return childContext(owner, contextOf(owner))
    }

    /** The context of the statements in [owner]'s block; [outer] is the context [owner] is in. */
    fun childContext(owner: PsiElement, outer: RenpyContext): RenpyContext {
        if (owner is RenpyDeclaration) {
            return when (owner.kind) {
                RenpyDeclKind.SCREEN -> RenpyContext.SCREEN
                RenpyDeclKind.TRANSFORM -> RenpyContext.ATL
                RenpyDeclKind.IMAGE -> if (firstWord(owner) == "layeredimage") RenpyContext.GENERIC else RenpyContext.ATL
                RenpyDeclKind.STYLE -> RenpyContext.STYLE
                RenpyDeclKind.LABEL -> RenpyContext.SCRIPT
                RenpyDeclKind.PYTHON -> RenpyContext.PYTHON
                RenpyDeclKind.DEFINE, RenpyDeclKind.DEFAULT -> RenpyContext.GENERIC
            }
        }
        return when (owner.node.elementType) {
            RenpyElementTypes.SHOW, RenpyElementTypes.SCENE, RenpyElementTypes.HIDE -> RenpyContext.ATL
            RenpyElementTypes.MENU -> RenpyContext.MENU
            RenpyElementTypes.MENU_CHOICE -> RenpyContext.SCRIPT
            RenpyElementTypes.PYTHON -> RenpyContext.PYTHON
            RenpyElementTypes.USE -> RenpyContext.SCREEN
            RenpyElementTypes.IF, RenpyElementTypes.WHILE -> outer
            RenpyElementTypes.INIT, RenpyElementTypes.TRANSLATE -> RenpyContext.SCRIPT
            else -> when (outer) {
                RenpyContext.SCREEN -> {
                    val header = headerText(owner)
                    if (firstWord(owner) == "transform" || Regex("""\bat\s+transform\s*:\s*$""").containsMatchIn(header)) RenpyContext.ATL
                    else RenpyContext.SCREEN
                }
                RenpyContext.ATL, RenpyContext.STYLE -> outer
                RenpyContext.SCRIPT -> when (firstWord(owner)) {
                    "camera" -> RenpyContext.ATL
                    "testcase", "testsuite" -> RenpyContext.GENERIC
                    else -> RenpyContext.SCRIPT
                }
                else -> RenpyContext.GENERIC
            }
        }
    }

    fun firstWord(statement: PsiElement): String? {
        var child = statement.firstChild
        while (child != null && (child is PsiWhiteSpace || child is PsiComment)) child = child.nextSibling
        val text = child?.text ?: return null
        return Regex("""^[A-Za-z_][A-Za-z_0-9]*""").find(text)?.value
    }

    /** The statement's first line. */
    fun headerText(statement: PsiElement): String = statement.text.substringBefore('\n')
}
