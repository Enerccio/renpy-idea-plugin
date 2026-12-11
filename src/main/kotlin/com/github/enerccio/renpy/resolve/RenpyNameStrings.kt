package com.github.enerccio.renpy.resolve

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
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
import com.intellij.psi.PsiPolyVariantReference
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

/** What a call's string names. */
enum class RenpyNameKind(val title: String, val declKind: RenpyDeclKind) {
    LABEL("Label", RenpyDeclKind.LABEL),
    SCREEN("Screen", RenpyDeclKind.SCREEN),
    IMAGE("Image", RenpyDeclKind.IMAGE),
}

/** The calls whose first argument is the name of a label, a screen or an image, as Ren'Py 8 defines them. */
object RenpyNameCalls {
    /** These go to the label or show the screen: naming one that does not exist is an error at run time. */
    private val GOES_TO = mapOf(
        RenpyNameKind.LABEL to setOf(
            "Jump", "Call", "Start", "Replay",
            "renpy.jump", "renpy.call", "renpy.call_in_new_context", "renpy.jump_out_of_context", "renpy.call_replay",
            "ui.jumps", "ui.jumpsoutofcontext", "ui.callsinnewcontext",
        ),
        RenpyNameKind.SCREEN to setOf(
            "Show", "ToggleScreen", "ShowTransient",
            "renpy.show_screen", "renpy.call_screen", "renpy.predict_screen", "renpy.start_predict_screen",
        ),
        // Ren'Py shows a placeholder for an image it does not know; lint does not check these.
        RenpyNameKind.IMAGE to setOf("renpy.show"),
    )

    /**
     * These only ask about one, or also take something else: a screen's tag (`Hide`,
     * `renpy.hide_screen`, `renpy.get_screen`), or a label `<name>_screen` (`ShowMenu`).
     */
    private val ASKS_ABOUT = mapOf(
        RenpyNameKind.LABEL to setOf("renpy.has_label", "renpy.seen_label", "renpy.mark_label_seen", "renpy.mark_label_unseen"),
        RenpyNameKind.SCREEN to setOf(
            "Hide", "ShowMenu", "renpy.hide_screen", "renpy.get_screen", "renpy.has_screen", "renpy.stop_predict_screen",
            "renpy.get_displayable", "renpy.set_focus",
        ),
        RenpyNameKind.IMAGE to setOf(
            "renpy.hide", "renpy.showing", "renpy.has_image", "renpy.seen_image", "renpy.can_show",
            "renpy.get_attributes", "renpy.check_image_attributes",
        ),
    )

    /** These take only an image's tag (any image of the tag is meant). */
    private val TAG_ONLY = setOf("renpy.hide", "renpy.get_attributes", "renpy.check_image_attributes")

    private val KINDS: Map<String, RenpyNameKind> = buildMap {
        for (table in listOf(GOES_TO, ASKS_ABOUT)) table.forEach { (kind, names) -> names.forEach { put(it, kind) } }
    }

    /** What the first argument of a call to [callee] names, or null when it names nothing known. */
    fun kindOf(callee: String): RenpyNameKind? = KINDS[callee]

    /** Whether naming something that does not exist is an error for [callee]. */
    fun mustExist(callee: String): Boolean = GOES_TO.values.any { callee in it }

    fun resolve(kind: RenpyNameKind, context: PsiElement, name: String, callee: String): List<PsiElement> = when (kind) {
        RenpyNameKind.LABEL -> RenpyIndex.find(RenpyIndexKeys.LABELS, RenpyPsiUtil.fullLabelName(context, name), context.project).toList()
        RenpyNameKind.SCREEN -> RenpyIndex.find(RenpyIndexKeys.SCREENS, name, context.project).toList()
        RenpyNameKind.IMAGE -> RenpyResolver.resolveImage(context.project, name, tagOnly = callee in TAG_ONLY)
    }

    fun variants(kind: RenpyNameKind, context: PsiElement): Array<Any> {
        val (key, icon) = when (kind) {
            RenpyNameKind.LABEL -> RenpyIndexKeys.LABELS to AllIcons.Nodes.Function
            RenpyNameKind.SCREEN -> RenpyIndexKeys.SCREENS to AllIcons.Nodes.Class
            RenpyNameKind.IMAGE -> return RenpyCompletionVariants.imageNames(context.project).toTypedArray()
        }
        return RenpyIndex.allKeys(key, context.project).map {
            LookupElementBuilder.create(it).withIcon(icon).withTypeText(kind.title.lowercase())
        }.toTypedArray()
    }

    /** The text inside a string literal's quotes, and its range in the literal. */
    fun contents(literal: String): Pair<String, TextRange>? {
        val m = Regex("""^([rRuUbB]{0,2})("{3}|'{3}|"|')(.*)\2$""", RegexOption.DOT_MATCHES_ALL).find(literal) ?: return null
        val start = m.groupValues[1].length + m.groupValues[2].length
        return m.groupValues[3] to TextRange(start, literal.length - m.groupValues[2].length)
    }
}

/** `Jump("start")` or `Show("inventory")` in Ren'Py code, such as a screen's `action`. */
class RenpyNameString(node: ASTNode) : ASTWrapperPsiElement(node) {
    val kind: RenpyNameKind
        get() = when (node.elementType) {
            RenpyElementTypes.SCREEN_STRING -> RenpyNameKind.SCREEN
            RenpyElementTypes.IMAGE_STRING -> RenpyNameKind.IMAGE
            else -> RenpyNameKind.LABEL
        }

    /** The name between the quotes. */
    val nameText: String get() = RenpyNameCalls.contents(text)?.first.orEmpty()

    /** The call's name: `Jump`, `Show`, `renpy.jump`, ... */
    val callee: String
        get() {
            val before = containingFile.viewProvider.contents.subSequence(0, textRange.startOffset)
            return Regex("""([A-Za-z_][A-Za-z_0-9.]*)\s*\(\s*$""").find(before)?.groupValues?.get(1).orEmpty()
        }

    override fun getReference(): PsiReference? {
        val range = RenpyNameCalls.contents(text)?.second ?: return null
        return RenpyNameStringReference(this, range)
    }

    override fun getReferences(): Array<PsiReference> = reference?.let { arrayOf(it) } ?: PsiReference.EMPTY_ARRAY
}

class RenpyNameStringReference(element: RenpyNameString, range: TextRange) :
    PsiPolyVariantReferenceBase<RenpyNameString>(element, range) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        RenpyNameCalls.resolve(element.kind, element, element.nameText, element.callee).map { PsiElementResolveResult(it) }.toTypedArray()

    override fun getVariants(): Array<Any> = RenpyNameCalls.variants(element.kind, element)

    override fun handleElementRename(newElementName: String): PsiElement {
        // Keep the prefix and quotes; only the name between them changes.
        val leaf = element.firstChild as? LeafPsiElement ?: return element
        val text = leaf.text
        leaf.replaceWithText(text.substring(0, rangeInElement.startOffset) + newElementName + text.substring(rangeInElement.endOffset))
        return element
    }

    override fun isReferenceTo(element: PsiElement): Boolean = isTarget(this.element.kind, element) && super.isReferenceTo(element)
}

/** An image can also be a file of `images/`; labels and screens are only declarations. */
private fun isTarget(kind: RenpyNameKind, element: PsiElement): Boolean =
    if (kind == RenpyNameKind.IMAGE) true else element is RenpyDeclaration && element.kind == kind.declKind

/**
 * `renpy.jump("start")`, `renpy.show_screen("inventory")`, `Jump(...)`, `Show(...)` in Python: in
 * Ren'Py files and in a game's `.py` files.
 */
class RenpyPythonNameReferenceContributor : PsiReferenceContributor() {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(PyStringLiteralExpression::class.java), object : PsiReferenceProvider() {
            override fun getReferencesByElement(element: PsiElement, context: ProcessingContext): Array<PsiReference> {
                val literal = element as PyStringLiteralExpression
                val kind = callee(literal)?.let { RenpyNameCalls.kindOf(it) } ?: return PsiReference.EMPTY_ARRAY
                if (!inGame(literal)) return PsiReference.EMPTY_ARRAY
                return arrayOf(RenpyPythonNameReference(literal, ElementManipulators.getValueTextRange(literal), kind))
            }
        })
    }

    companion object {
        /** The call [literal] is the first argument of, if it names a label or a screen. */
        fun callee(literal: PyStringLiteralExpression): String? {
            val args = literal.parent as? PyArgumentList ?: return null
            if (args.arguments.firstOrNull() !== literal) return null
            val call = args.parent as? PyCallExpression ?: return null
            val name = call.callee?.text?.replace(Regex("\\s+"), "") ?: return null
            return name.takeIf { RenpyNameCalls.kindOf(it) != null }
        }

        private fun inGame(element: PsiElement): Boolean {
            if (InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) is RenpyPythonCode) return true
            val file = element.containingFile?.originalFile?.virtualFile ?: return false
            return RenpyProjectUtil.gameBaseFor(file) != null
        }
    }
}

class RenpyPythonNameReference(element: PyStringLiteralExpression, range: TextRange, val kind: RenpyNameKind) :
    PsiPolyVariantReferenceBase<PyStringLiteralExpression>(element, range) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
        // Labels and screens are global names: resolve from the Ren'Py file that holds this Python, if any.
        val context = InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) ?: element
        val callee = RenpyPythonNameReferenceContributor.callee(element).orEmpty()
        return RenpyNameCalls.resolve(kind, context, element.stringValue, callee).map { PsiElementResolveResult(it) }.toTypedArray()
    }

    override fun getVariants(): Array<Any> = RenpyNameCalls.variants(kind, element)

    override fun isReferenceTo(element: PsiElement): Boolean = isTarget(kind, element) && super.isReferenceTo(element)
}

/**
 * Find usages and rename of a label or screen also look in strings: `Jump("x")` and `Show("x")` in
 * screens, `renpy.jump("x")` in Python, where the default search, which reads code only, does not.
 */
class RenpyNameStringSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
    override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
        val declaration = parameters.elementToSearch as? RenpyDeclaration ?: return
        val word = when (declaration.kind) {
            // A local label (`start.inner`) is found by its last part; the longer name is then checked.
            RenpyDeclKind.LABEL -> declaration.name?.let { RenpyPsiUtil.fullLabelName(declaration, it) }?.substringAfterLast('.')
            RenpyDeclKind.SCREEN -> declaration.name
            // Strings name an image by its tag and some of its attributes: search for the tag.
            RenpyDeclKind.IMAGE -> declaration.name?.substringBefore(' ')
            else -> null
        } ?: return
        parameters.optimizer.searchWord(word, parameters.effectiveSearchScope, UsageSearchContext.IN_STRINGS, true, declaration)
    }
}

/** `Jump("x")`, `Show("x")`, `renpy.call("x")`, ... naming a label or screen that does not exist. */
class RenpyUndefinedNameStringInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            val (callee, reference) = when (element) {
                is RenpyNameString -> element.callee to element.reference
                is PyStringLiteralExpression -> RenpyPythonNameReferenceContributor.callee(element) to
                    element.references.firstOrNull { it is RenpyPythonNameReference }
                else -> return
            }
            if (callee == null || !RenpyNameCalls.mustExist(callee) || reference == null) return
            val kind = RenpyNameCalls.kindOf(callee) ?: return
            val name = reference.canonicalText
            if (name.isEmpty() || (reference as? PsiPolyVariantReference)?.multiResolve(false)?.isNotEmpty() == true) return
            // Images can be made in Python (renpy.image) and by the SDK: judged only with an SDK, as a weak warning.
            val type = if (kind == RenpyNameKind.IMAGE) {
                if (com.github.enerccio.renpy.index.RenpySdkCommon.dir(element.project) == null) return
                ProblemHighlightType.WEAK_WARNING
            } else ProblemHighlightType.LIKE_UNKNOWN_SYMBOL
            holder.registerProblem(element, "${kind.title} '$name' is not defined", type, reference.rangeInElement)
        }
    }
}
