package com.github.enerccio.renpy.resolve

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.ElementManipulators
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceContributor
import com.intellij.psi.PsiReferenceProvider
import com.intellij.psi.PsiReferenceRegistrar
import com.intellij.psi.ResolveResult
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.util.ProcessingContext
import com.intellij.util.Processor
import com.jetbrains.python.psi.PyArgumentList
import com.jetbrains.python.psi.PyCallExpression
import com.jetbrains.python.psi.PyStringLiteralExpression

/** The calls whose first argument is the name of a label. */
object RenpyLabelCalls {
    /** These go to the label: naming one that does not exist is an error at run time. */
    val GOES_TO = setOf(
        "Jump", "Call", "Start", "Replay",
        "renpy.jump", "renpy.call", "renpy.call_in_new_context", "renpy.jump_out_of_context", "renpy.call_replay",
        "ui.jumps", "ui.jumpsoutofcontext", "ui.callsinnewcontext",
    )

    /** These only ask about a label. */
    val ASKS_ABOUT = setOf("renpy.has_label", "renpy.seen_label", "renpy.mark_label_seen", "renpy.mark_label_unseen")

    fun isLabelCall(callee: String) = callee in GOES_TO || callee in ASKS_ABOUT

    fun labels(context: PsiElement, name: String): List<RenpyDeclaration> =
        RenpyIndex.find(RenpyIndexKeys.LABELS, RenpyPsiUtil.fullLabelName(context, name), context.project).toList()

    fun variants(context: PsiElement): Array<Any> =
        RenpyIndex.allKeys(RenpyIndexKeys.LABELS, context.project).map {
            LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Function).withTypeText("label")
        }.toTypedArray()

    /** The text inside a string literal's quotes, and its range in the literal. */
    fun contents(literal: String): Pair<String, TextRange>? {
        val m = Regex("""^([rRuUbB]{0,2})("{3}|'{3}|"|')(.*)\2$""", RegexOption.DOT_MATCHES_ALL).find(literal) ?: return null
        val start = m.groupValues[1].length + m.groupValues[2].length
        return m.groupValues[3] to TextRange(start, literal.length - m.groupValues[2].length)
    }
}

/** `Jump("start")` in Ren'Py code, such as a screen's `action`. */
class RenpyLabelString(node: ASTNode) : ASTWrapperPsiElement(node) {
    val labelName: String get() = RenpyLabelCalls.contents(text)?.first.orEmpty()

    /** The call's name: `Jump`, `renpy.jump`, ... */
    val callee: String
        get() {
            val before = containingFile.viewProvider.contents.subSequence(0, textRange.startOffset)
            return Regex("""([A-Za-z_][A-Za-z_0-9.]*)\s*\(\s*$""").find(before)?.groupValues?.get(1).orEmpty()
        }

    override fun getReference(): PsiReference? {
        val range = RenpyLabelCalls.contents(text)?.second ?: return null
        return RenpyLabelStringReference(this, range)
    }

    override fun getReferences(): Array<PsiReference> = reference?.let { arrayOf(it) } ?: PsiReference.EMPTY_ARRAY
}

class RenpyLabelStringReference(element: RenpyLabelString, range: TextRange) :
    PsiPolyVariantReferenceBase<RenpyLabelString>(element, range) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        RenpyLabelCalls.labels(element, element.labelName).map { PsiElementResolveResult(it) }.toTypedArray()

    override fun getVariants(): Array<Any> = RenpyLabelCalls.variants(element)

    override fun handleElementRename(newElementName: String): PsiElement {
        // Keep the prefix and quotes; only the name between them changes.
        val leaf = element.firstChild as? LeafPsiElement ?: return element
        val text = leaf.text
        leaf.replaceWithText(text.substring(0, rangeInElement.startOffset) + newElementName + text.substring(rangeInElement.endOffset))
        return element
    }

    override fun isReferenceTo(element: PsiElement): Boolean =
        element is RenpyDeclaration && element.kind == RenpyDeclKind.LABEL && super.isReferenceTo(element)
}

/** `renpy.jump("start")`, `Jump("start")`, ... in Python: in Ren'Py files and in a game's `.py` files. */
class RenpyPythonLabelReferenceContributor : PsiReferenceContributor() {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(PyStringLiteralExpression::class.java), object : PsiReferenceProvider() {
            override fun getReferencesByElement(element: PsiElement, context: ProcessingContext): Array<PsiReference> {
                val literal = element as PyStringLiteralExpression
                if (callee(literal) == null || !inGame(literal)) return PsiReference.EMPTY_ARRAY
                val range = ElementManipulators.getValueTextRange(literal)
                return arrayOf(RenpyPythonLabelReference(literal, range))
            }
        })
    }

    companion object {
        /** The label call [literal] is the first argument of, or null. */
        fun callee(literal: PyStringLiteralExpression): String? {
            val args = literal.parent as? PyArgumentList ?: return null
            if (args.arguments.firstOrNull() !== literal) return null
            val call = args.parent as? PyCallExpression ?: return null
            val name = call.callee?.text?.replace(Regex("\\s+"), "") ?: return null
            return name.takeIf { RenpyLabelCalls.isLabelCall(it) }
        }

        private fun inGame(element: PsiElement): Boolean {
            if (InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) is RenpyPythonCode) return true
            val file = element.containingFile?.originalFile?.virtualFile ?: return false
            return RenpyProjectUtil.gameBaseFor(file) != null
        }
    }
}

class RenpyPythonLabelReference(element: PyStringLiteralExpression, range: TextRange) :
    PsiPolyVariantReferenceBase<PyStringLiteralExpression>(element, range) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
        // Labels are global names: resolve from the Ren'Py file that holds this Python, if any.
        val context = InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) ?: element
        return RenpyLabelCalls.labels(context, element.stringValue).map { PsiElementResolveResult(it) }.toTypedArray()
    }

    override fun getVariants(): Array<Any> = RenpyLabelCalls.variants(element)

    override fun isReferenceTo(element: PsiElement): Boolean =
        element is RenpyDeclaration && element.kind == RenpyDeclKind.LABEL && super.isReferenceTo(element)
}

/**
 * Find usages and rename of a label also look in strings: `Jump("x")` in screens and
 * `renpy.jump("x")` in Python, where the default search, which reads code only, does not.
 */
class RenpyLabelStringSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
    override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
        val label = parameters.elementToSearch as? RenpyDeclaration ?: return
        if (label.kind != RenpyDeclKind.LABEL) return
        val name = label.name?.let { RenpyPsiUtil.fullLabelName(label, it) } ?: return
        // A local label (`start.inner`) is found by its last part, the longer name is then checked.
        parameters.optimizer.searchWord(name.substringAfterLast('.'), parameters.effectiveSearchScope, UsageSearchContext.IN_STRINGS, true, label)
    }
}

/** `Jump("x")`, `renpy.call("x")`, ... naming a label that does not exist. */
class RenpyUndefinedLabelStringInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            val (callee, reference) = when (element) {
                is RenpyLabelString -> element.callee to element.reference
                is PyStringLiteralExpression -> RenpyPythonLabelReferenceContributor.callee(element) to
                    element.references.firstOrNull { it is RenpyPythonLabelReference }
                else -> return
            }
            if (callee !in RenpyLabelCalls.GOES_TO || reference == null) return
            val name = reference.canonicalText
            if (name.isEmpty() || (reference as? com.intellij.psi.PsiPolyVariantReference)?.multiResolve(false)?.isNotEmpty() == true) return
            holder.registerProblem(element, "Label '$name' is not defined", ProblemHighlightType.LIKE_UNKNOWN_SYMBOL, reference.rangeInElement)
        }
    }
}
