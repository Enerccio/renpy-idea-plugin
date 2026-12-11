package com.github.enerccio.renpy.resolve

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementFactory
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.ResolveResult
import com.intellij.psi.impl.source.resolve.ResolveCache

class RenpyReference(element: RenpyReferenceElement, range: TextRange) :
    PsiPolyVariantReferenceBase<RenpyReferenceElement>(element, range) {

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        ResolveCache.getInstance(element.project).resolveWithCaching(this, RESOLVER, false, incompleteCode)

    override fun handleElementRename(newElementName: String): PsiElement =
        element.replace(RenpyElementFactory.createReference(element.project, element.kind, newElementName))

    override fun getVariants(): Array<Any> = RenpyCompletionVariants.variants(element).toTypedArray()

    private object Resolver : ResolveCache.PolyVariantResolver<RenpyReference> {
        override fun resolve(ref: RenpyReference, incompleteCode: Boolean): Array<ResolveResult> =
            RenpyResolver.resolve(ref.element).map { PsiElementResolveResult(it) }.toTypedArray()
    }

    companion object {
        private val RESOLVER = Resolver
    }
}

object RenpyResolver {
    fun resolve(ref: RenpyReferenceElement): List<PsiElement> {
        val project = ref.project
        val name = ref.refName
        if (name.isEmpty()) return emptyList()
        return when (ref.kind) {
            RenpyRefKind.LABEL -> RenpyIndex.find(RenpyIndexKeys.LABELS, labelKey(ref, name), project).toList()
            RenpyRefKind.SCREEN -> RenpyIndex.find(RenpyIndexKeys.SCREENS, name, project).toList()
            RenpyRefKind.STYLE -> RenpyIndex.find(RenpyIndexKeys.STYLES, name, project).toList()
            RenpyRefKind.CHARACTER -> RenpyIndex.find(RenpyIndexKeys.CHARACTERS, name, project)
                .ifEmpty { RenpyIndex.find(RenpyIndexKeys.STORE, name, project) }.toList()
            RenpyRefKind.TRANSFORM -> (RenpyIndex.find(RenpyIndexKeys.TRANSFORMS, name, project) +
                RenpyIndex.find(RenpyIndexKeys.STORE, name, project)).distinct()
            RenpyRefKind.TRANSITION -> RenpyIndex.find(RenpyIndexKeys.STORE, name, project).toList()
            RenpyRefKind.IMAGE -> resolveImage(project, name, tagOnly = ref.parent?.node?.elementType == RenpyElementTypes.HIDE)
        }
    }

    /** `.local` refers to a local label of the global label it appears under. */
    fun labelKey(ref: PsiElement, name: String): String = RenpyPsiUtil.fullLabelName(ref, name)

    /**
     * An image reference names a tag and attributes. An image with exactly those attributes wins;
     * otherwise every image of that tag that has at least those attributes is a candidate. `hide`
     * only needs the tag ([tagOnly]).
     */
    fun resolveImage(project: com.intellij.openapi.project.Project, spec: String, tagOnly: Boolean): List<PsiElement> {
        val words = spec.split(' ').filter { it.isNotEmpty() && !it.startsWith("-") }
        val tag = words.firstOrNull() ?: return emptyList()
        val attrs = words.drop(1).toSet()

        val candidates = mutableListOf<Pair<Set<String>, PsiElement>>()
        for (decl in RenpyIndex.find(RenpyIndexKeys.IMAGES, tag, project)) {
            candidates += decl.imageAttributes.toSet() to decl
        }
        val psiManager = PsiManager.getInstance(project)
        for (image in RenpyImages.byTag(project)[tag].orEmpty()) {
            psiManager.findFile(image.file)?.let { candidates += image.attributes.toSet() to it }
        }
        if (candidates.isEmpty()) return emptyList()
        if (tagOnly) return candidates.map { it.second }
        candidates.filter { it.first == attrs }.takeIf { it.isNotEmpty() }?.let { exact -> return exact.map { it.second } }
        return candidates.filter { it.first.containsAll(attrs) }.map { it.second }
    }
}

object RenpyCompletionVariants {
    /** Every image name of the game and the SDK: declared, or from a file in `images/`. */
    fun imageNames(project: com.intellij.openapi.project.Project): List<LookupElement> {
        val names = linkedSetOf<String>()
        for (tag in RenpyIndex.allKeys(RenpyIndexKeys.IMAGES, project)) {
            RenpyIndex.find(RenpyIndexKeys.IMAGES, tag, project).mapNotNullTo(names) { it.name }
        }
        RenpyImages.byTag(project).values.flatten().mapTo(names) { it.name }
        return names.map { LookupElementBuilder.create(it).withIcon(AllIcons.FileTypes.Image).withTypeText("image") }
    }

    fun variants(ref: RenpyReferenceElement): List<LookupElement> {
        val project = ref.project
        fun keys(key: com.intellij.psi.stubs.StubIndexKey<String, RenpyDeclaration>) =
            RenpyIndex.allKeys(key, project).filter { it.isNotEmpty() && !it.startsWith("_") }

        return when (ref.kind) {
            RenpyRefKind.LABEL -> {
                val global = RenpyPsiUtil.globalLabelAt(ref.containingFile, ref.textRange.startOffset)
                keys(RenpyIndexKeys.LABELS).flatMap { key ->
                    val item = LookupElementBuilder.create(key).withIcon(AllIcons.Nodes.Method).withTypeText("label")
                    if (global != null && key.startsWith("$global.")) {
                        listOf(item, LookupElementBuilder.create(key.removePrefix(global)).withIcon(AllIcons.Nodes.Method).withTypeText("local label"))
                    } else listOf(item)
                }
            }
            RenpyRefKind.SCREEN -> keys(RenpyIndexKeys.SCREENS).map { LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Class).withTypeText("screen") }
            RenpyRefKind.STYLE -> keys(RenpyIndexKeys.STYLES).map { LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Property).withTypeText("style") }
            RenpyRefKind.CHARACTER -> keys(RenpyIndexKeys.CHARACTERS).map { LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Template).withTypeText("character") }
            RenpyRefKind.TRANSFORM -> keys(RenpyIndexKeys.TRANSFORMS).map { LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Function).withTypeText("transform") }
            RenpyRefKind.TRANSITION -> keys(RenpyIndexKeys.STORE).filter { '.' !in it }.map { LookupElementBuilder.create(it).withTypeText("store") }
            RenpyRefKind.IMAGE -> {
                // Past the tag, attributes are completed one word at a time (RenpyCompletionContributor).
                val typed = ref.text.substringBefore(com.intellij.codeInsight.completion.CompletionUtilCore.DUMMY_IDENTIFIER_TRIMMED)
                if (typed.trim().contains(' ')) return emptyList()
                imageNames(project)
            }
        }
    }
}
