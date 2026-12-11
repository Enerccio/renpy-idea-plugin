package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.project.RenpyProjectUtil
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
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.util.PsiTreeUtil

/** Whether [file] is in a `tl` folder (`game/tl/<language>/...`), where translations live. */
internal fun isTranslationFile(file: VirtualFile?): Boolean {
    var dir = file?.parent
    while (dir != null) {
        if (dir.name == "tl" && dir.parent?.name == "game") return true
        dir = dir.parent
    }
    return false
}

private fun statementOfFirstLeaf(leaf: PsiElement, type: com.intellij.psi.tree.IElementType): PsiElement? {
    if (leaf.firstChild != null) return null
    val statement = PsiTreeUtil.findFirstParent(leaf) { it.node?.elementType == type } ?: return null
    return statement.takeIf { PsiTreeUtil.firstChild(it) === leaf }
}

/** The range of a statement's first line, relative to the statement. */
private fun firstLineRange(statement: PsiElement): TextRange {
    val text = statement.text
    val end = text.indexOf('\n').let { if (it < 0) text.length else it }
    return TextRange(0, text.substring(0, end).trimEnd().length.coerceAtLeast(1))
}

/**
 * Gutter icons between dialogue and its translations: on a say line, to its `translate` blocks;
 * on a `translate <language> <id>:` block, back to the line it translates.
 */
class RenpyTranslationLineMarkerProvider : RelatedItemLineMarkerProvider() {
    override fun collectNavigationMarkers(element: PsiElement, result: MutableCollection<in RelatedItemLineMarkerInfo<*>>) {
        val project = element.project
        statementOfFirstLeaf(element, RenpyElementTypes.SAY)?.let { say ->
            val ids = RenpyTranslationIds.idsOf(say)
            if (ids.isEmpty()) return
            val translations = ids.flatMap { RenpyTranslations.translations(project, it) }
            if (translations.isEmpty()) return
            val languages = translations.map { it.language }.distinct().sorted().joinToString(", ")
            val id = ids.singleOrNull() ?: "${ids.size} paragraphs"
            result += NavigationGutterIconBuilder.create(AllIcons.Nodes.ResourceBundle)
                .setTargets(NotNullLazyValue.lazy { translations.mapNotNull { it.element(project) } })
                .setTooltipText("Translated into $languages ($id)")
                .setPopupTitle("Translations of $id")
                .createLineMarkerInfo(element)
            return
        }
        statementOfFirstLeaf(element, RenpyElementTypes.TRANSLATE)?.let { translate ->
            val id = RenpyTranslations.identifierOf(translate) ?: return
            result += NavigationGutterIconBuilder.create(AllIcons.Gutter.ImplementingMethod)
                .setTargets(NotNullLazyValue.lazy { listOfNotNull(RenpyTranslations.source(project, id)) })
                .setTooltipText("Go to the dialogue $id translates")
                .setPopupTitle("Dialogue")
                .createLineMarkerInfo(element)
        }
    }
}

/**
 * Dialogue that one of the project's translation languages has no `translate` block for. Only
 * reported once the project has translations (`game/tl/<language>`).
 */
class RenpyUntranslatedDialogueInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val file = holder.file
        if (isTranslationFile(file.virtualFile)) return PsiElementVisitor.EMPTY_VISITOR
        val languages = RenpyTranslations.languages(holder.project)
        if (languages.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        val ids = RenpyTranslationIds.ids(file)
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element.node?.elementType != RenpyElementTypes.SAY) return
                val elementIds = ids[element] ?: return
                // A monologue is translated only when each of its paragraphs is.
                val missing = languages.filterTo(sortedSetOf()) { language ->
                    elementIds.any { id -> RenpyTranslations.translations(holder.project, id).none { it.language == language } }
                }
                if (missing.isEmpty()) return
                val fixes = missing.take(3).map { GenerateTranslationsFix(it) }.toTypedArray<LocalQuickFix>()
                holder.registerProblem(
                    element, firstLineRange(element), "Not translated into ${missing.joinToString(", ")}", *fixes,
                )
            }
        }
    }
}

/**
 * A `translate <language> <id>:` block for dialogue that no longer exists (it was changed or
 * deleted, so Ren'Py made it a new identifier). Ren'Py ignores such blocks.
 */
class RenpyStaleTranslationInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element.node?.elementType != RenpyElementTypes.TRANSLATE) return
            val id = RenpyTranslations.identifierOf(element) ?: return
            // Without a label the identifier names no file to look in: leave it alone.
            if (RenpyTranslations.isGenerated(id) && !RenpyTranslations.hasLabel(id)) return
            if (RenpyTranslations.source(holder.project, id) != null) return
            holder.registerProblem(
                holder.manager.createProblemDescriptor(
                    element, firstLineRange(element), "No dialogue has the identifier $id: this translation is not used",
                    ProblemHighlightType.LIKE_UNUSED_SYMBOL, isOnTheFly, RemoveTranslationFix(),
                ),
            )
        }
    }
}

/** Runs Ren'Py's `translate <language>` for the file's game. */
class GenerateTranslationsFix(private val language: String) : LocalQuickFix {
    override fun getFamilyName(): String = "Generate Ren'Py translations"
    override fun getName(): String = "Generate $language translations"
    override fun startInWriteAction(): Boolean = false

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val file = descriptor.psiElement?.containingFile?.virtualFile ?: return
        val base = RenpyProjectUtil.gameBaseFor(file) ?: RenpyProjectUtil.gameBase(project) ?: return
        RenpyTranslationGenerator.generate(project, base, RenpyTranslateOptions(language))
    }
}

class RemoveTranslationFix : LocalQuickFix {
    override fun getFamilyName(): String = "Remove unused translation"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val translate = descriptor.psiElement ?: return
        // Take the `# game/x.rpy:N` comment Ren'Py writes above the block along with it.
        val document = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(translate.containingFile) ?: return
        var start = translate.textRange.startOffset
        val line = document.getLineNumber(start)
        if (line > 0) {
            val previous = document.getText(TextRange(document.getLineStartOffset(line - 1), document.getLineEndOffset(line - 1)))
            if (previous.trimStart().startsWith("# ")) start = document.getLineStartOffset(line - 1)
        }
        var end = translate.textRange.endOffset
        while (end < document.textLength && document.charsSequence[end] == '\n') end++
        document.deleteString(start, end)
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitDocument(document)
    }
}
