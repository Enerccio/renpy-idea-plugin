package com.github.enerccio.renpy.python

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.QualifiedName
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyQualifiedExpression
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.resolve.PyReferenceResolveProvider
import com.jetbrains.python.psi.resolve.fromFoothold
import com.jetbrains.python.psi.resolve.resolveQualifiedName
import com.jetbrains.python.psi.resolve.RatedResolveResult
import com.jetbrains.python.psi.types.TypeEvalContext

/**
 * Python in a `.rpy` file runs in Ren'Py's store, one namespace shared by every file. A name the
 * injected fragment does not define itself resolves to:
 *  1. a store name declared anywhere in the game or in the SDK's `renpy/common`: `define`,
 *     `default`, or a name bound in a `python` block of another file (as its Python element);
 *  2. a name of Ren'Py's default store (`renpy/defaultstore.py`): `Character`, `Dissolve`,
 *     `renpy`, `config` and everything `renpy.minstore` exports.
 */
class RenpyStoreResolveProvider : PyReferenceResolveProvider {
    override fun resolveName(element: PyQualifiedExpression, context: TypeEvalContext): List<RatedResolveResult> {
        if (element.isQualified) return emptyList()
        val name = element.referencedName ?: return emptyList()
        if (renpyHost(element) == null) return emptyList()
        storeDeclarations(element, name).takeIf { it.isNotEmpty() }?.let { found ->
            return found.map { RatedResolveResult(RatedResolveResult.RATE_NORMAL, it) }
        }
        return defaultStore(element)?.multiResolveName(name).orEmpty()
            .mapNotNull { it.element?.let { e -> RatedResolveResult(RatedResolveResult.RATE_LOW, e) } }
    }

    companion object {
        /** The Ren'Py code an injected Python element belongs to, or null if it is not one. */
        fun renpyHost(element: PsiElement): RenpyPythonCode? =
            InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) as? RenpyPythonCode

        private fun storeDeclarations(element: PsiElement, name: String): List<PsiElement> {
            val ownFile = element.containingFile
            return RenpyIndex.find(RenpyIndexKeys.STORE, name, element.project).mapNotNull { decl ->
                if (decl.kind == RenpyDeclKind.PYTHON) pythonElement(decl)?.takeIf { it.containingFile != ownFile } ?: decl.takeIf { pythonElement(it) == null }
                else decl
            }
        }

        /** The Python function, class or assignment target that a PYTHON store declaration stands for. */
        fun pythonElement(decl: RenpyDeclaration): PsiElement? {
            val id = decl.nameIdentifier ?: return null
            val leaf = InjectedLanguageManager.getInstance(decl.project)
                .findInjectedElementAt(decl.containingFile, id.textRange.startOffset) ?: return null
            return PsiTreeUtil.getParentOfType(leaf, PyTargetExpression::class.java, PyFunction::class.java, PyClass::class.java)
        }

        /** `renpy/defaultstore.py` of the project's interpreter (the Ren'Py SDK's). */
        fun defaultStore(foothold: PsiElement): PyFile? {
            return resolveQualifiedName(QualifiedName.fromDottedString("renpy.defaultstore"), fromFoothold(foothold))
                .filterIsInstance<PyFile>().firstOrNull()
        }
    }
}
