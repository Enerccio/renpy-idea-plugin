package com.github.enerccio.renpy.python

import com.github.enerccio.renpy.lang.RenpyFileType
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.util.RecursionManager
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.types.PyTypeProviderBase
import com.jetbrains.python.psi.types.PyType
import com.jetbrains.python.psi.types.TypeEvalContext

/**
 * The type of a store variable bound in another Ren'Py file (`$ game = Game()`, `define e =
 * Character(...)`). Python in `.rpy` files is injected and has no stubs, and highlighting may
 * only read other files' stubs, so `game.runner` lost `game`'s type at the file boundary. The
 * assignment's own file is read for it instead, in a context of that file.
 */
class RenpyStoreTypeProvider : PyTypeProviderBase() {
    override fun getReferenceType(referenceTarget: PsiElement, context: TypeEvalContext, anchor: PsiElement?): Ref<PyType>? {
        val target = referenceTarget as? PyTargetExpression ?: return null
        if (context.maySwitchToAST(target)) return null
        val ilm = InjectedLanguageManager.getInstance(target.project)
        val home = ilm.getTopLevelFile(target) ?: return null
        if (home.fileType != RenpyFileType) return null
        val type = RecursionManager.doPreventingRecursion(target, true) {
            TypeEvalContext.codeAnalysis(target.project, target.containingFile).getType(target)
        } ?: return null
        return Ref.create(type)
    }
}
