package com.github.enerccio.renpy.inspection

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.github.enerccio.renpy.python.RenpyStoreResolveProvider
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.jetbrains.python.codeInsight.dataflow.scope.ScopeUtil
import com.jetbrains.python.psi.PyAugAssignmentStatement
import com.jetbrains.python.psi.PyElementVisitor
import com.jetbrains.python.psi.PyQualifiedExpression
import com.jetbrains.python.psi.PyReferenceExpression
import com.jetbrains.python.psi.PyTargetExpression

/**
 * A `define`d name that Python changes while the game runs (`$ x = …`, `python:`). Ren'Py does not
 * save or roll back what `define` declares, so the change is lost on load; `default` is meant for
 * that. Init-time code (`init python`, `python early`), `python hide`, screens and functions'
 * locals are not the store's and are left alone.
 */
class RenpyDefineChangedInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PyElementVisitor() {
        override fun visitPyTargetExpression(node: PyTargetExpression) = check(node, holder)

        override fun visitPyAugAssignmentStatement(node: PyAugAssignmentStatement) {
            (node.target as? PyReferenceExpression)?.let { check(it, holder) }
        }
    }

    private fun check(target: PyQualifiedExpression, holder: ProblemsHolder) {
        val name = target.referencedName ?: return
        val host = RenpyStoreResolveProvider.renpyHost(target) ?: return
        val namespace = runtimeStore(host) ?: return
        val key = when (val qualifier = target.qualifier) {
            null -> {
                // Only the module level of the fragment is the store; a function's names are its own.
                if (ScopeUtil.getScopeOwner(target) !is PsiFile) return
                if (namespace.isEmpty()) name else "$namespace.$name"
            }
            else -> if (qualifier.text == "store") name else return
        }
        val project = target.project
        val declarations = RenpyIndex.find(RenpyIndexKeys.STORE, key, project, RenpyIndex.gameScope(project))
        if (declarations.any { it.kind == RenpyDeclKind.DEFAULT }) return
        val define = declarations.firstOrNull { it.kind == RenpyDeclKind.DEFINE } ?: return
        val fixes = if (PLAIN.matches(define.text.substringBefore('\n'))) {
            arrayOf<LocalQuickFix>(DeclareWithDefaultFix(SmartPointerManager.createPointer(define)))
        } else {
            LocalQuickFix.EMPTY_ARRAY
        }
        holder.registerProblem(
            target,
            "'$key' is declared with define, so this change is not saved or rolled back: declare it with default",
            *fixes,
        )
    }

    /**
     * The store namespace Python in [host] assigns to while the game runs (`""` for `store`), or
     * null when it does not assign to the store then.
     */
    private fun runtimeStore(host: RenpyPythonCode): String? {
        // A `$` line holds its code; a `python:` statement holds it in its block.
        var e: PsiElement? = host.parent?.let { if (it.node.elementType == RenpyElementTypes.BLOCK) it.parent else it }
        var namespace = ""
        val statement = e
        when (statement?.node?.elementType) {
            RenpyElementTypes.PYTHON_LINE -> {}
            RenpyElementTypes.PYTHON -> {
                val words = RenpyUnreachableStatementInspection.header(statement).split(Regex("[\\s:]+"))
                if ("early" in words || "hide" in words) return null
                val inAt = words.indexOf("in")
                if (inAt >= 0) namespace = words.getOrNull(inAt + 1)?.removePrefix("store.")?.takeIf { it != "store" }.orEmpty()
            }
            else -> return null
        }
        while (e != null && e !is PsiFile) {
            if (e.node.elementType == RenpyElementTypes.INIT) return null
            if (e is RenpyDeclaration && e.kind == RenpyDeclKind.SCREEN) return null
            e = e.parent
        }
        return namespace
    }

    private class DeclareWithDefaultFix(private val define: SmartPsiElementPointer<RenpyDeclaration>) : LocalQuickFix {
        override fun getFamilyName() = "Declare with default"
        override fun startInWriteAction() = true
        override fun getElementToMakeWritable(currentFile: PsiFile) = define.element?.containingFile ?: currentFile

        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val decl = define.element ?: return
            val document = PsiDocumentManager.getInstance(project).getDocument(decl.containingFile) ?: return
            val start = decl.textRange.startOffset
            if (document.charsSequence.subSequence(start, start + "define".length).toString() != "define") return
            document.replaceString(start, start + "define".length, "default")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }

    companion object {
        /** `define name = value`: the form `default` takes too (no priority, no `+=`). */
        private val PLAIN = Regex("""^define\s+[A-Za-z_][A-Za-z_0-9.]*\s*=(?!=).*""")
    }
}
