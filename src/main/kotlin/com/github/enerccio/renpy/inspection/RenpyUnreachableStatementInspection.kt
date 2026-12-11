package com.github.enerccio.renpy.inspection

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.lang.RenpyFile
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes as E
import com.github.enerccio.renpy.translation.isTranslationFile
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace

/**
 * Statements nothing can reach, found as Ren'Py's `lint` finds them (`check_unreachables` and the
 * nodes' `get_reachable`):
 * - every label is reachable (Python can jump to any of them), and so is what follows its block;
 * - `jump` and `return` end the flow; `call` does not;
 * - a `menu` always continues after itself, whatever its choices do;
 * - an `if` continues after itself unless it has an `else` (or a `True` branch) and no branch
 *   reaches its end; `while True:` never continues;
 * - `return`, init-time statements (`define`, `default`, `image`, `screen`, `transform`, `style`,
 *   `init`, `python early`), translations and test cases are never reported, and the flow after
 *   them is reachable only if they are.
 * Only the outermost unreachable statement is reported: what it contains is unreachable with it.
 * Statements a game registers itself can define their own reachability, so they are not judged.
 */
class RenpyUnreachableStatementInspection : LocalInspectionTool() {
    override fun checkFile(file: PsiFile, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        if (file !is RenpyFile || isTranslationFile(file.virtualFile)) return null
        val vf = file.virtualFile ?: return null
        if (!RenpyIndex.gameScope(file.project).contains(vf)) return null
        val problems = mutableListOf<ProblemDescriptor>()
        val known = com.github.enerccio.renpy.completion.RenpyVocabularyService.getInstance().forProject(file.project)
            .statements.mapTo(HashSet()) { it.substringBefore(' ') }
        Walk(known) { statement ->
            problems += manager.createProblemDescriptor(
                statement, "Unreachable statement", RemoveUnreachableFix(),
                ProblemHighlightType.LIKE_UNUSED_SYMBOL, isOnTheFly,
            )
        }.list(statements(file), reached = false, reporting = true)
        return problems.toTypedArray()
    }

    /** Follows the flow through statement lists, reporting statements it never reaches. */
    private class Walk(private val knownStatements: Set<String>, private val report: (PsiElement) -> Unit) {
        /** Runs [list] entered with [reached]; returns whether its end is reached. */
        fun list(list: List<PsiElement>, reached: Boolean, reporting: Boolean): Boolean {
            var r = reached
            var i = 0
            while (i < list.size) {
                val s = list[i]
                if (s.node.elementType == E.IF && word(s) == "if") {
                    val chain = mutableListOf(s)
                    while (i + 1 < list.size && list[i + 1].node.elementType == E.IF && word(list[i + 1]) in setOf("elif", "else")) chain += list[++i]
                    r = ifChain(chain, r, reporting)
                } else {
                    r = statement(s, r, reporting)
                }
                i++
            }
            return r
        }

        /** Runs [s] entered with [r]; returns whether the statement after it is reached. */
        private fun statement(s: PsiElement, r: Boolean, reporting: Boolean): Boolean {
            val type = s.node.elementType
            if (s is RenpyDeclaration) {
                return when (s.kind) {
                    // Reachable whatever comes before; its block runs into what follows it.
                    RenpyDeclKind.LABEL -> list(block(s), reached = true, reporting = reporting)
                    // Init-time statements: never reported, and they pass on what reached them.
                    else -> r
                }
            }
            when (type) {
                E.INIT, E.TRANSLATE -> return r
                E.RETURN -> return false
                E.PYTHON -> if (header(s).split(Regex("[\\s:]+")).contains("early")) return r
                E.GENERIC -> {
                    val w = word(s)
                    if (w in WEAK_WORDS) return r
                    // A statement of the game's own can say what it reaches (`reachable=` when it is
                    // registered), which only running the game shows: never reported, nor what it holds.
                    if (w !in knownStatements) {
                        list(block(s), r, reporting = false)
                        return r
                    }
                }
            }
            val hasLabel = s.children.any { it is RenpyDeclaration && it.kind == RenpyDeclKind.LABEL }
            // `menu name:` is a label at the menu.
            val entered = r || (type == E.MENU && hasLabel)
            val reported = !entered && reporting
            if (reported) report(s)
            val inner = reporting && !reported
            return when (type) {
                E.JUMP -> false
                // `call x from y` puts the label `y` right after the call.
                E.CALL -> r || hasLabel
                E.MENU -> {
                    block(s).filter { it.node.elementType == E.MENU_CHOICE }.forEach { list(block(it), entered, inner) }
                    entered
                }
                E.WHILE -> {
                    list(block(s), r, inner)
                    r && condition(s) != "True"
                }
                else -> {
                    // A creator-defined statement's script block (`example:`) runs when it does.
                    list(block(s), r, inner)
                    r
                }
            }
        }

        private fun ifChain(chain: List<PsiElement>, r: Boolean, reporting: Boolean): Boolean {
            val reported = !r && reporting
            if (reported) report(chain.first())
            var branchesReachEnd = false
            var entered = r
            var always = false
            for (branch in chain) {
                if (list(block(branch), entered, reporting && !reported)) branchesReachEnd = true
                // Branches after one that is always taken are never tried.
                if (word(branch) == "else" || condition(branch) == "True") {
                    always = true
                    entered = false
                }
            }
            return (r && !always) || branchesReachEnd
        }
    }

    private class RemoveUnreachableFix : LocalQuickFix {
        override fun getFamilyName() = "Remove unreachable statement"
        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            descriptor.psiElement?.delete()
        }
    }

    companion object {
        /** Statements lint never reports: test cases and `rpy python …`. */
        private val WEAK_WORDS = setOf("testcase", "testsuite", "rpy")

        fun statements(parent: PsiElement): List<PsiElement> =
            parent.children.filter { it !is PsiWhiteSpace && it !is PsiComment && it !is PsiErrorElement && it.node.elementType != E.BLOCK }

        fun block(statement: PsiElement): List<PsiElement> =
            statement.children.filter { it.node.elementType == E.BLOCK }.flatMap { statements(it) }

        fun word(statement: PsiElement): String? = Regex("""^\s*([A-Za-z_]+)""").find(statement.text)?.groupValues?.get(1)

        /** The statement's first line, up to its block. */
        fun header(statement: PsiElement): String {
            val block = statement.children.firstOrNull { it.node.elementType == E.BLOCK }
            val end = (block?.textRange?.startOffset ?: statement.textRange.endOffset) - statement.textRange.startOffset
            return statement.text.substring(0, end).replace(Regex("#[^\\n]*"), "").trim()
        }

        /** `if x:` → `x`; `else:` → `True`, as Ren'Py stores it. */
        fun condition(statement: PsiElement): String {
            val h = header(statement).removeSuffix(":").trim()
            val w = word(statement) ?: return h
            if (w == "else") return "True"
            return h.removePrefix(w).trim().replace(Regex("\\s+"), " ")
        }
    }
}
