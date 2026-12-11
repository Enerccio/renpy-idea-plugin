package com.github.enerccio.renpy.inspection

import com.github.enerccio.renpy.completion.RenpyVocabularyService
import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.stats.RenpyDialogueStats
import com.github.enerccio.renpy.translation.SayCode
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker

/** Ren'Py's `renpy.text.extras.check_text_tags`, over `textsupport.tokenize`. */
object RenpyTextTags {
    /** The tags of [s] as `tokenize` reads them, or the error it raises. */
    fun tags(s: String): Result<List<String>> {
        val tags = mutableListOf<String>()
        var i = 0
        while (i < s.length) {
            if (s[i] != '{') { i++; continue }
            if (i + 1 < s.length && s[i + 1] == '{') { i += 2; continue }
            val end = s.indexOf('}', i + 1)
            if (end < 0) return Result.failure(IllegalArgumentException("Open text tag at end of string ${pyRepr(s)}."))
            val tag = s.substring(i + 1, end)
            if (tag.isEmpty()) return Result.failure(IllegalArgumentException("Empty text tag in ${pyRepr(s)}."))
            tags += tag
            i = end + 1
        }
        return Result.success(tags)
    }

    /**
     * The first problem with [s]'s text tags, worded as Ren'Py words it, or null. [known] maps each
     * tag to whether it takes a closing tag; null means custom tags are unknown, so no tag is reported
     * as unknown.
     */
    fun check(s: String, known: Map<String, Boolean>?, checkUnclosed: Boolean = false): String? {
        val tags = tags(s).getOrElse { return it.message }
        val stack = ArrayDeque<String>()
        for (raw in tags) {
            if (raw.startsWith("#")) continue
            val text = raw.substringBefore('=').substringBefore(':')
            if (text.startsWith("/")) {
                if (stack.isEmpty()) return "Close text tag '{$text}' does not match an open text tag."
                if (stack.last() != text.substring(1)) return "Close text tag '{$text}' does not match open text tag '{${stack.last()}}'."
                stack.removeLast()
                continue
            }
            val paired = if (known == null) true else known[text] ?: return "Text tag '$text' is not known."
            if (paired) stack.addLast(text)
        }
        if (checkUnclosed && stack.isNotEmpty()) {
            return "One or more text tags were left open at the end of the string: " + stack.joinToString(", ") { pyRepr(it) }
        }
        return null
    }

    /** Python's `repr` of a string, as Ren'Py's messages quote it. */
    fun pyRepr(s: String): String {
        val quote = if (s.contains('\'') && !s.contains('"')) '"' else '\''
        val body = buildString {
            for (c in s) when {
                c == '\\' -> append("\\\\")
                c == quote -> append('\\').append(c)
                c == '\n' -> append("\\n")
                c == '\t' -> append("\\t")
                c == '\r' -> append("\\r")
                else -> append(c)
            }
        }
        return "$quote$body$quote"
    }

    /**
     * The tags this project's Ren'Py knows: the SDK's `text_tags` and the game's own
     * `config.custom_text_tags["x"] = …` and `config.self_closing_custom_text_tags["x"] = …`.
     * Null when the game fills those in a way not read here (a dict, `update`, a loop).
     */
    fun known(project: Project): Map<String, Boolean>? = CachedValuesManager.getManager(project).getCachedValue(project) {
        CachedValueProvider.Result.create(compute(project), PsiModificationTracker.getInstance(project))
    }

    private val CUSTOM = Regex("""(self_closing_)?custom_text_tags\s*\[\s*(['"])([^'"]*)\2\s*]\s*=""")

    private fun compute(project: Project): Map<String, Boolean>? {
        val tags = HashMap(RenpyVocabularyService.getInstance().forProject(project).text_tags)
        tags[""] = true
        var readable = true
        PsiSearchHelper.getInstance(project).processAllFilesWithWord("custom_text_tags", RenpyIndex.gameScope(project), { file ->
            val text = file.text
            val all = Regex("""custom_text_tags""").findAll(text).count()
            val matches = CUSTOM.findAll(text).toList()
            matches.forEach { tags[it.groupValues[3]] = it.groupValues[1].isEmpty() }
            if (matches.size != all) readable = false
            readable
        }, true)
        return if (readable) tags else null
    }
}

/**
 * Text tags in dialogue and menu choices that Ren'Py's lint rejects (unknown, closed out of order,
 * a `{` without its `}`), and, as a weak warning, tags left open: Ren'Py closes those at the end
 * of the line, which is rarely what was meant.
 */
class RenpyTextTagInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            val texts = when (element.node.elementType) {
                RenpyElementTypes.SAY -> RenpyDialogueStats.texts(element)
                RenpyElementTypes.MENU_CHOICE -> literal(element)?.let { SayCode.dialogueString(it.text) }?.let { listOf(it) }
                else -> null
            } ?: return
            val target = literal(element) ?: element
            val known = RenpyTextTags.known(element.project)
            for (text in texts) {
                RenpyTextTags.check(text, known)?.let {
                    holder.registerProblem(target, it, ProblemHighlightType.GENERIC_ERROR_OR_WARNING)
                    return
                }
            }
            for (text in texts) {
                RenpyTextTags.check(text, known, checkUnclosed = true)?.let {
                    holder.registerProblem(target, "$it; Ren'Py closes them there", ProblemHighlightType.WEAK_WARNING)
                    return
                }
            }
        }
    }

    /** The statement's own string: the dialogue or the choice. */
    private fun literal(statement: PsiElement): PsiElement? =
        generateSequence(statement.firstChild) { it.nextSibling }.firstOrNull { it.node.elementType in RenpyTokenTypes.STRINGS }
}
