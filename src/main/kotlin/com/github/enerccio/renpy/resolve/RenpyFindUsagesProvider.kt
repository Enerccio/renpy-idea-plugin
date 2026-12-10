package com.github.enerccio.renpy.resolve

import com.github.enerccio.renpy.lang.RenpyLexer
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.TokenSet

class RenpyFindUsagesProvider : FindUsagesProvider {
    override fun getWordsScanner(): WordsScanner = DefaultWordsScanner(
        RenpyLexer(),
        TokenSet.create(RenpyTokenTypes.IDENTIFIER, RenpyTokenTypes.KEYWORD),
        RenpyTokenTypes.COMMENTS,
        RenpyTokenTypes.STRINGS,
    )

    override fun canFindUsagesFor(element: PsiElement): Boolean = element is RenpyDeclaration
    override fun getHelpId(element: PsiElement): String? = null
    override fun getType(element: PsiElement): String = (element as? RenpyDeclaration)?.kind?.title ?: ""
    override fun getDescriptiveName(element: PsiElement): String =
        (element as? RenpyDeclaration)?.let { if (it.kind == com.github.enerccio.renpy.psi.RenpyDeclKind.LABEL) it.indexKey else it.name } ?: ""
    override fun getNodeText(element: PsiElement, useFullName: Boolean): String = getDescriptiveName(element)
}
