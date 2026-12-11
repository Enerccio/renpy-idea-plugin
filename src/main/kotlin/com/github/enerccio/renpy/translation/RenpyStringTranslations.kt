package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor

/**
 * Strings and their `translate <language> strings:` translations, by text. Keys start with a kind:
 * [SOURCE] + text → offsets where the game (or `renpy/common`) has it as a translatable string;
 * [LITERAL] + text → present when any string literal of a script means it (Ren'Py's text
 * displayable translates every string it shows, `_()` or not); [TRANSLATED] + text →
 * `language:offset` of its `old` lines; [LANGUAGES] → the languages a file translates strings into.
 * Files under `game/tl` give only translations, as Ren'Py does not scan them for strings.
 */
class RenpyStringIndex : FileBasedIndexExtension<String, String>() {
    override fun getName(): ID<String, String> = NAME
    override fun getVersion(): Int = 1
    override fun dependsOnFileContent(): Boolean = true
    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer(): DataExternalizer<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(RenpyFileType)

    override fun getIndexer(): DataIndexer<String, String, FileContent> = DataIndexer { input ->
        val result = HashMap<String, String>()
        val languages = LinkedHashSet<String>()
        for (t in RenpyStrings.translations(input.contentAsText)) {
            if (t.language == "None") continue
            languages += t.language
            result.merge(TRANSLATED + t.text, "${t.language}:${t.offset}") { a, b -> "$a;$b" }
        }
        if (languages.isNotEmpty()) result[LANGUAGES] = languages.joinToString(";")
        if (!isTranslationFile(input.file)) {
            val psi = input.psiFile
            for (s in RenpyStrings.scan(psi)) result.merge(SOURCE + s.text, s.offset.toString()) { a, b -> "$a;$b" }
            for (v in RenpyStrings.literalValues(psi)) result[LITERAL + v] = ""
        }
        result
    }

    companion object {
        val NAME: ID<String, String> = ID.create("renpy.strings")
        const val SOURCE = "s\u0000"
        const val LITERAL = "l\u0000"
        const val TRANSLATED = "t\u0000"
        const val LANGUAGES = "\u0000languages"
    }
}

/** Lookups between a game's strings and their translations. */
object RenpyStringTranslations {
    private val index get() = FileBasedIndex.getInstance()

    /** Translations live in the game; strings also come from `renpy/common`. */
    private fun translationScope(project: Project) = GlobalSearchScope.projectScope(project)

    /** The languages the game translates its strings or its dialogue into. */
    fun languages(project: Project): Set<String> {
        val result = sortedSetOf<String>()
        index.getValues(RenpyStringIndex.NAME, RenpyStringIndex.LANGUAGES, translationScope(project))
            .forEach { it.split(';').filterTo(result) { l -> l.isNotEmpty() } }
        result += RenpyTranslations.languages(project)
        return result
    }

    fun translations(project: Project, text: String): List<RenpyTranslation> {
        val result = ArrayList<RenpyTranslation>()
        index.processValues(RenpyStringIndex.NAME, RenpyStringIndex.TRANSLATED + text, null, { file, value ->
            for (entry in value.split(';')) {
                val offset = entry.substringAfterLast(':').toIntOrNull() ?: continue
                result += RenpyTranslation(entry.substringBeforeLast(':'), file, offset)
            }
            true
        }, translationScope(project))
        return result.sortedBy { it.language }
    }

    /** Where the game or `renpy/common` has [text] as a translatable string. */
    fun sources(project: Project, text: String): List<Pair<VirtualFile, Int>> {
        val result = ArrayList<Pair<VirtualFile, Int>>()
        index.processValues(RenpyStringIndex.NAME, RenpyStringIndex.SOURCE + text, null, { file, value ->
            value.split(';').mapNotNullTo(result) { o -> o.toIntOrNull()?.let { file to it } }
            true
        }, RenpyIndex.scope(project))
        return result
    }

    /** Whether any script of the game or `renpy/common` has [text]: a translation of it can be used. */
    fun isUsed(project: Project, text: String): Boolean {
        val scope = RenpyIndex.scope(project)
        return !index.processValues(RenpyStringIndex.NAME, RenpyStringIndex.SOURCE + text, null, { _, _ -> false }, scope) ||
            !index.processValues(RenpyStringIndex.NAME, RenpyStringIndex.LITERAL + text, null, { _, _ -> false }, scope)
    }

    /** The translatable strings of [file] by the offset of their first literal. */
    fun stringsOf(file: PsiFile): Map<Int, String> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(
            RenpyStrings.scan(file).associate { it.offset to it.text },
            PsiModificationTracker.MODIFICATION_COUNT,
        )
    }

    /** The `old` lines of [file] by offset. */
    fun translationsOf(file: PsiFile): Map<Int, RenpyStringTranslation> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(
            RenpyStrings.translations(file.viewProvider.contents).associateBy { it.offset },
            PsiModificationTracker.MODIFICATION_COUNT,
        )
    }

    fun elementAt(project: Project, file: VirtualFile, offset: Int): PsiElement? =
        PsiManager.getInstance(project).findFile(file)?.findElementAt(offset)

    /** A short form of [text] for messages. */
    fun shown(text: String): String {
        val one = text.replace("\n", "\\n")
        return if (one.length > 40) one.take(37) + "…" else one
    }
}

/**
 * Gutter icons between strings and their translations: on a menu choice or `_("…")` string, to its
 * `old` lines; on an `old` line, back to where the game has the string.
 */
class RenpyStringTranslationLineMarkerProvider : RelatedItemLineMarkerProvider() {
    override fun collectNavigationMarkers(element: PsiElement, result: MutableCollection<in RelatedItemLineMarkerInfo<*>>) {
        if (element.firstChild != null) return
        val project = element.project
        val file = element.containingFile ?: return
        val offset = element.textRange.startOffset
        if (element.node.elementType == RenpyTokenTypes.STRING && !isTranslationFile(file.virtualFile)) {
            val text = RenpyStringTranslations.stringsOf(file)[offset] ?: return
            val translations = RenpyStringTranslations.translations(project, text)
            if (translations.isEmpty()) return
            result += NavigationGutterIconBuilder.create(AllIcons.Nodes.ResourceBundle)
                .setTargets(NotNullLazyValue.lazy { translations.mapNotNull { RenpyStringTranslations.elementAt(project, it.file, it.offset) } })
                .setTooltipText("Translated into ${translations.map { it.language }.distinct().joinToString(", ")}")
                .setPopupTitle("Translations of \"${RenpyStringTranslations.shown(text)}\"")
                .createLineMarkerInfo(element)
            return
        }
        val old = RenpyStringTranslations.translationsOf(file)[offset] ?: return
        val sources = RenpyStringTranslations.sources(project, old.text)
        if (sources.isEmpty()) return
        result += NavigationGutterIconBuilder.create(AllIcons.Gutter.ImplementedMethod)
            .setTargets(NotNullLazyValue.lazy { sources.mapNotNull { (f, o) -> RenpyStringTranslations.elementAt(project, f, o) } })
            .setTooltipText("Go to the string this translates")
            .setPopupTitle("\"${RenpyStringTranslations.shown(old.text)}\" in the game")
            .createLineMarkerInfo(element)
    }
}

/** A menu choice or `_("…")` string of the game that a language the game has does not translate. */
class RenpyUntranslatedStringInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val file = holder.file
        val vf = file.virtualFile ?: return PsiElementVisitor.EMPTY_VISITOR
        if (isTranslationFile(vf) || !RenpyIndex.gameScope(holder.project).contains(vf)) return PsiElementVisitor.EMPTY_VISITOR
        val languages = RenpyStringTranslations.languages(holder.project)
        if (languages.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        val strings = RenpyStringTranslations.stringsOf(file)
        if (strings.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element.node.elementType != RenpyTokenTypes.STRING) return
                val text = strings[element.textRange.startOffset] ?: return
                val missing = languages - RenpyStringTranslations.translations(holder.project, text).mapTo(HashSet()) { it.language }
                if (missing.isEmpty()) return
                val fixes = missing.take(3).map { GenerateTranslationsFix(it) }.toTypedArray<LocalQuickFix>()
                holder.registerProblem(element, "Not translated into ${missing.joinToString(", ")}", *fixes)
            }
        }
    }
}

/**
 * An `old` line for a string no script of the game or Ren'Py has: Ren'Py never shows it, so the
 * translation is not used (the string was changed or removed).
 */
class RenpyStaleStringTranslationInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val olds = RenpyStringTranslations.translationsOf(holder.file)
        if (olds.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element.firstChild != null) return
                val old = olds[element.textRange.startOffset] ?: return
                if (RenpyStringTranslations.isUsed(holder.project, old.text)) return
                val statement = element.parent?.takeIf { it.node.elementType == RenpyElementTypes.GENERIC } ?: element
                val line = statement.text.substringBefore('\n').trimEnd()
                holder.registerProblem(
                    holder.manager.createProblemDescriptor(
                        statement, TextRange(0, line.length.coerceAtLeast(1)),
                        "No script has the string \"${RenpyStringTranslations.shown(old.text)}\": this translation is not used",
                        ProblemHighlightType.LIKE_UNUSED_SYMBOL, isOnTheFly, RemoveStringTranslationFix(),
                    ),
                )
            }
        }
    }
}

/** Removes an `old` line, the `new` line after it and the `# file:line` comment above it. */
class RemoveStringTranslationFix : LocalQuickFix {
    override fun getFamilyName(): String = "Remove unused translation"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val old = descriptor.psiElement ?: return
        val document = PsiDocumentManager.getInstance(project).getDocument(old.containingFile) ?: return
        val first = document.getLineNumber(old.textRange.startOffset)
        fun line(n: Int) = document.getText(TextRange(document.getLineStartOffset(n), document.getLineEndOffset(n))).trim()
        var startLine = first
        if (first > 0 && line(first - 1).startsWith("# ")) startLine = first - 1
        var endLine = first
        while (endLine + 1 < document.lineCount && !line(endLine + 1).startsWith("new ") && line(endLine + 1) != "new") {
            if (line(endLine + 1).startsWith("old ")) break
            endLine++
        }
        if (endLine + 1 < document.lineCount && line(endLine + 1).startsWith("new")) endLine++
        // And the blank line Ren'Py leaves after the pair.
        if (endLine + 1 < document.lineCount && line(endLine + 1).isEmpty()) endLine++
        val end = if (endLine + 1 < document.lineCount) document.getLineStartOffset(endLine + 1) else document.textLength
        document.deleteString(document.getLineStartOffset(startLine), end)
        PsiDocumentManager.getInstance(project).commitDocument(document)
    }
}
