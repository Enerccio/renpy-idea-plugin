package com.github.enerccio.renpy.python

import com.intellij.codeInspection.InspectionSuppressor
import com.intellij.codeInspection.SuppressQuickFix
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.codeInsight.dataflow.scope.ScopeUtil

/**
 * PyCharm's checks that do not fit the Python of Ren'Py scripts. The store's names are set by
 * statements that run at different moments, often with dialogue that shows them (`[money]`) in
 * between, so `default money = 0` followed by `$ money = 5` is not a redeclaration.
 */
class RenpyPythonInspectionSuppressor : InspectionSuppressor {
    override fun isSuppressedFor(element: PsiElement, toolId: String): Boolean {
        if (toolId !in STORE_LEVEL) return false
        if (RenpyStoreResolveProvider.renpyHost(element) == null) return false
        // Inside a function, a name set twice without use is still worth a warning.
        val named = PsiTreeUtil.getNonStrictParentOfType(element, com.jetbrains.python.psi.PyElement::class.java) ?: return false
        return ScopeUtil.getScopeOwner(named) is PsiFile
    }

    override fun getSuppressActions(element: PsiElement?, toolId: String): Array<SuppressQuickFix> = SuppressQuickFix.EMPTY_ARRAY

    private companion object {
        val STORE_LEVEL = setOf("PyRedeclaration")
    }
}
