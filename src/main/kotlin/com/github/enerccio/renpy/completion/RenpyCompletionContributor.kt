package com.github.enerccio.renpy.completion

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.lang.RenpyLanguage
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.github.enerccio.renpy.resolve.RenpyImages
import com.intellij.codeInsight.completion.AddSpaceInsertHandler
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * Completion that is not a reference to something declared: statement keywords at the start of
 * a line, screen language statements and properties, ATL, style properties, image attributes,
 * text tags and `[variables]` in dialogue. The words come from [RenpyVocabulary], that is from the
 * project's SDK itself. Names that are declared somewhere (labels, screens, images, ...) are
 * completed by their references (see `RenpyReference`).
 */
class RenpyCompletionContributor : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val position = parameters.position
        val file = position.containingFile ?: return
        if (file.language != RenpyLanguage) return
        if (PsiTreeUtil.getParentOfType(position, RenpyPythonCode::class.java, false) != null) return
        val project = file.project
        val vocabulary = RenpyVocabularyService.getInstance().forProject(project)
        val offset = parameters.offset

        if (position.node.elementType == RenpyTokenTypes.STRING) {
            completeInString(position, offset, vocabulary, project, result)
            return
        }
        if (position.node.elementType == RenpyTokenTypes.COMMENT) return

        val text = file.viewProvider.contents
        var lineStart = offset
        while (lineStart > 0 && text[lineStart - 1] != '\n') lineStart--
        var firstChar = lineStart
        while (firstChar < text.length && (text[firstChar] == ' ' || text[firstChar] == '\t')) firstChar++
        val atLineStart = position.textRange.startOffset == firstChar

        // `translate fr<caret>`: the languages the game already has translations for.
        if (Regex("""^translate\s+[A-Za-z_0-9]*$""").matches(text.subSequence(firstChar, offset))) {
            com.github.enerccio.renpy.translation.RenpyTranslations.languages(project).forEach {
                result.addElement(LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.ResourceBundle).withTypeText("language").withInsertHandler(AddSpaceInsertHandler.INSTANCE))
            }
            result.stopHere()
            return
        }

        val ref = PsiTreeUtil.getParentOfType(position, RenpyReferenceElement::class.java, false)
        if (ref != null && ref.kind == RenpyRefKind.IMAGE) {
            completeImageAttributes(ref, offset, project, result)
            return
        }

        val statement = statementOfLine(position, firstChar) ?: return
        val context = RenpyContexts.contextOf(statement)
        val owner = statement.parent?.takeIf { it.node.elementType == RenpyElementTypes.BLOCK }?.parent
        when (context) {
            RenpyContext.SCRIPT -> if (atLineStart) {
                (vocabulary.statements + EXTRA_SCRIPT_STATEMENTS).distinct().forEach { result.addElement(keyword(it)) }
            }
            RenpyContext.SCREEN -> {
                if (atLineStart) {
                    vocabulary.screen.keys.forEach { result.addElement(keyword(it)) }
                    owner?.let { RenpyContexts.firstWord(it) }?.let { vocabulary.screen[it] }?.let { addProperties(it, vocabulary, result) }
                } else {
                    RenpyContexts.firstWord(statement)?.let { vocabulary.screen[it] }?.let { addProperties(it, vocabulary, result) }
                }
            }
            RenpyContext.ATL -> {
                if (atLineStart) vocabulary.atl_keywords.forEach { result.addElement(keyword(it)) }
                vocabulary.atl_properties.forEach { result.addElement(property(it, "transform property")) }
                vocabulary.atl_warpers.forEach { result.addElement(LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Function).withTypeText("warper").withInsertHandler(AddSpaceInsertHandler.INSTANCE)) }
            }
            RenpyContext.STYLE -> addStyleProperties(vocabulary.allStyleProperties, vocabulary, result)
            else -> {}
        }
    }

    /** The statement that begins on the caret's line and contains [position]. */
    private fun statementOfLine(position: PsiElement, lineFirstChar: Int): PsiElement? {
        var e: PsiElement? = position
        while (e != null && e !is PsiFile) {
            val parent = e.parent
            if (e.textRange.startOffset == lineFirstChar && (parent is PsiFile || parent?.node?.elementType == RenpyElementTypes.BLOCK)) return e
            e = parent
        }
        return null
    }

    private fun addProperties(statement: RenpyScreenStatement, vocabulary: RenpyVocabulary, result: CompletionResultSet) {
        statement.keywords.forEach { result.addElement(property(it, "property")) }
        addStyleProperties(statement.styles, vocabulary, result)
    }

    /** Style properties, and their `hover_`/`selected_`/... forms once the typed text starts with such a prefix. */
    private fun addStyleProperties(styles: Collection<String>, vocabulary: RenpyVocabulary, result: CompletionResultSet) {
        val typed = result.prefixMatcher.prefix
        styles.forEach { result.addElement(property(it, "style property")) }
        for (prefix in vocabulary.style_prefixes) {
            if (typed.length >= 2 && (typed.startsWith(prefix) || prefix.startsWith(typed))) {
                styles.forEach { result.addElement(property(prefix + it, "style property")) }
            }
        }
    }

    /** `show eileen ha<caret>`: the attributes that images with the same tag use. */
    private fun completeImageAttributes(ref: RenpyReferenceElement, offset: Int, project: Project, result: CompletionResultSet) {
        val before = ref.text.substring(0, (offset - ref.textRange.startOffset).coerceIn(0, ref.textLength))
        val words = before.split(Regex("\\s+"))
        if (words.size < 2) return // still typing the tag: the reference completes whole names
        val tag = words[0]
        val typed = words.subList(1, words.size - 1).map { it.removePrefix("-") }.toSet()
        val partial = words.last().removePrefix("-")
        val attributes = imageAttributes(tag, project) - typed
        val matcher = result.withPrefixMatcher(partial)
        attributes.forEach { matcher.addElement(LookupElementBuilder.create(it).withIcon(AllIcons.FileTypes.Image).withTypeText("$tag attribute")) }
        result.stopHere()
    }

    /** `[name` and `{tag` (or `{/tag`) inside a dialogue string. */
    private fun completeInString(position: PsiElement, offset: Int, vocabulary: RenpyVocabulary, project: Project, result: CompletionResultSet) {
        val before = position.text.substring(0, (offset - position.textRange.startOffset).coerceIn(0, position.textLength))
        val brace = before.lastIndexOf('{')
        val bracket = before.lastIndexOf('[')
        if (brace > before.lastIndexOf('}') && brace > bracket && !before.substring(0, brace).endsWith("{")) {
            val typed = before.substring(brace + 1)
            val closing = typed.startsWith("/")
            val matcher = result.withPrefixMatcher(typed.removePrefix("/"))
            for ((tag, closes) in vocabulary.text_tags) {
                if (closing && !closes) continue
                matcher.addElement(LookupElementBuilder.create(tag).withIcon(AllIcons.Nodes.Tag).withTypeText(if (closes) "text tag {/$tag}" else "text tag"))
            }
            result.stopHere()
        } else if (bracket > before.lastIndexOf(']') && bracket > brace) {
            val typed = before.substring(bracket + 1)
            val matcher = result.withPrefixMatcher(typed)
            RenpyIndex.allKeys(RenpyIndexKeys.STORE, project).filter { !it.startsWith("_") }.forEach {
                matcher.addElement(LookupElementBuilder.create(it).withIcon(AllIcons.Nodes.Variable).withTypeText("store"))
            }
            result.stopHere()
        }
    }

    private fun keyword(word: String) =
        LookupElementBuilder.create(word).bold().withTypeText("statement").withInsertHandler(AddSpaceInsertHandler.INSTANCE)

    private fun property(name: String, type: String) =
        LookupElementBuilder.create(name).withIcon(AllIcons.Nodes.Property).withTypeText(type).withInsertHandler(AddSpaceInsertHandler.INSTANCE)

    companion object {
        /** Statements the parser reads as part of another (`init python`, `elif`), not in its tables. */
        private val EXTRA_SCRIPT_STATEMENTS = listOf("init python", "python early", "elif", "else")

        /** Attributes of [tag]: the other words of its images' names, and a layered image's `attribute` lines. */
        fun imageAttributes(tag: String, project: Project): Set<String> {
            val result = sortedSetOf<String>()
            for (decl in RenpyIndex.find(RenpyIndexKeys.IMAGES, tag, project)) {
                decl.name?.split(' ')?.drop(1)?.filterTo(result) { it.isNotEmpty() }
                if (RenpyContexts.firstWord(decl) == "layeredimage") {
                    Regex("""(?m)^\s*attribute\s+([A-Za-z_0-9]+)""").findAll(decl.text).mapTo(result) { it.groupValues[1] }
                }
            }
            RenpyImages.byTag(project)[tag]?.forEach { image -> image.name.split(' ').drop(1).filterTo(result) { it.isNotEmpty() } }
            return result
        }
    }
}
