package com.github.enerccio.renpy.inspection

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.index.RenpySdkCommon
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.github.enerccio.renpy.resolve.RenpyImages
import com.github.enerccio.renpy.resolve.RenpyResolver
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.util.PsiTreeUtil

/**
 * Names that resolve to nothing in the game or the SDK's `renpy/common`.
 *
 * Labels and screens are reported as unknown symbols. Styles are never reported: Ren'Py creates
 * them on first use. Images, characters, transforms and
 * transitions can also be created from Python (`renpy.image`, assignments in `.py` modules), so
 * they are weak warnings, and they are not reported at all when no SDK is configured (the
 * engine's built-ins such as `left`, `dissolve` and `narrator` would all look undefined).
 */
class RenpyUndefinedReferenceInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is RenpyReferenceElement) return
            val (message, type) = problem(element) ?: return
            holder.registerProblem(element, message, type)
        }
    }

    companion object {
        const val SHORT_NAME = "RenpyUndefinedReference"

        /** What this inspection reports for [element], or null when it is defined (or not judged). */
        fun problem(element: RenpyReferenceElement): Pair<String, ProblemHighlightType>? {
            val name = element.refName
            if (name.isEmpty() || RenpyResolver.resolve(element).isNotEmpty()) return null
            val hasSdk = RenpySdkCommon.dir(element.project) != null
            val (what, type) = when (element.kind) {
                RenpyRefKind.LABEL -> "Label" to ProblemHighlightType.LIKE_UNKNOWN_SYMBOL
                RenpyRefKind.SCREEN -> "Screen" to ProblemHighlightType.LIKE_UNKNOWN_SYMBOL
                // Ren'Py creates a style on first use (`style a is b` makes `b` from `default`), so an
                // undeclared style is valid; references still resolve and navigate when declared.
                RenpyRefKind.STYLE -> return null
                RenpyRefKind.IMAGE -> if (hasSdk) imageProblem(element, name) ?: return null else return null
                RenpyRefKind.CHARACTER -> if (hasSdk) "Character" to ProblemHighlightType.WEAK_WARNING else return null
                RenpyRefKind.TRANSFORM -> if (hasSdk) "Transform" to ProblemHighlightType.WEAK_WARNING else return null
                RenpyRefKind.TRANSITION -> if (hasSdk) "Transition" to ProblemHighlightType.WEAK_WARNING else return null
            }
            return "$what '$name' is not defined" to type
        }

        private fun imageProblem(ref: RenpyReferenceElement, name: String): Pair<String, ProblemHighlightType>? {
        val tag = name.substringBefore(' ')
        val tagKnown = RenpyIndex.find(RenpyIndexKeys.IMAGES, tag, ref.project).isNotEmpty() ||
            RenpyImages.byTag(ref.project).containsKey(tag)
        return (if (tagKnown) "No image of tag '$tag' matches; image" else "Image") to ProblemHighlightType.WEAK_WARNING
        }
    }
}

/**
 * Declarations Ren'Py itself rejects when they repeat in the game: labels (a load error, see
 * `script.py`), `default` (a runtime error) and plain `define name = …` (reported by lint).
 * The SDK's own script is not compared against the game: games override it on purpose.
 */
class RenpyDuplicateDeclarationInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is RenpyDeclaration) return
            val key = element.indexKey.ifEmpty { return }
            val (indexKey, what) = when (element.kind) {
                RenpyDeclKind.LABEL -> RenpyIndexKeys.LABELS to "Label"
                RenpyDeclKind.DEFAULT -> RenpyIndexKeys.STORE to "Default"
                RenpyDeclKind.DEFINE -> if (isPlainAssignment(element) && key !in LINT_IGNORE) RenpyIndexKeys.STORE to "Define" else return
                else -> return
            }
            val scope = RenpyIndex.gameScope(element.project)
            if (!scope.contains(element.containingFile.virtualFile ?: return)) return
            val others = RenpyIndex.find(indexKey, key, element.project, scope)
                .filter { it != element && it.kind == element.kind && (it.kind != RenpyDeclKind.DEFINE || isPlainAssignment(it)) }
            val other = others.firstOrNull() ?: return
            val where = other.containingFile.name + ":" + (other.containingFile.viewProvider.document
                ?.getLineNumber(other.textOffset)?.plus(1) ?: "?")
            holder.registerProblem(
                element.nameIdentifier ?: element,
                "$what '$key' is also defined at $where",
                if (element.kind == RenpyDeclKind.DEFINE) ProblemHighlightType.WARNING else ProblemHighlightType.GENERIC_ERROR,
            )
        }
    }

    /** `define x = …` (not `+=`/`|=`, not `define x[k] = …`), the only form lint compares. */
    private fun isPlainAssignment(decl: RenpyDeclaration): Boolean {
        val next = PsiTreeUtil.skipWhitespacesAndCommentsForward(decl.nameIdentifier ?: return false) ?: return false
        return next.node.elementType == RenpyTokenTypes.OPERATOR && next.text == "="
    }

    private companion object {
        /** `config.lint_ignore_redefine` default in 8.6. */
        val LINT_IGNORE = setOf("gui.about")
    }
}
