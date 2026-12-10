package com.github.enerccio.renpy.flow

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.github.enerccio.renpy.translation.isTranslationFile
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

enum class RenpyFlowNodeKind { LABEL, SCREEN }

/** How control gets from one node to another. */
enum class RenpyFlowEdgeKind(val title: String) {
    JUMP("jump"),
    CALL("call"),
    /** A menu choice whose block jumps or calls. */
    CHOICE("menu choice"),
    /** The end of a label's block runs on into the next label. */
    FALLTHROUGH("falls through"),
    /** `Jump("x")`, `Call("x")`, `Start("x")`, `renpy.jump("x")`, ... in a screen or Python. */
    ACTION("action"),
}

class RenpyFlowNode(
    val name: String,
    val kind: RenpyFlowNodeKind,
    val file: VirtualFile,
    val offset: Int,
    /** Say statements directly in the label (not in labels nested in it). */
    val dialogueLines: Int,
    val words: Int,
) {
    val isEntry: Boolean get() = kind == RenpyFlowNodeKind.LABEL && name in ENTRY_LABELS
    override fun toString() = name

    companion object {
        /** Labels Ren'Py itself goes to. */
        val ENTRY_LABELS = setOf(
            "start", "splashscreen", "main_menu", "before_main_menu", "after_load", "after_warp", "quit",
            "after_main_menu", "_start", "hide_windows",
        )
    }
}

class RenpyFlowEdge(
    val from: RenpyFlowNode,
    val to: RenpyFlowNode,
    val kind: RenpyFlowEdgeKind,
    /** The menu choice's text, for [RenpyFlowEdgeKind.CHOICE]. */
    val caption: String?,
    /** Inside an `if`/`while`: only taken sometimes. */
    val conditional: Boolean,
    val file: VirtualFile,
    val offset: Int,
)

/**
 * The game's story as a graph: its labels (and screens that send the player to a label), and
 * how control moves between them. Built from the project's own `.rpy` files, not translations
 * or the SDK.
 */
class RenpyFlowGraph(
    val nodes: List<RenpyFlowNode>,
    val edges: List<RenpyFlowEdge>,
    /** Label names that appear as a string somewhere (`Tutorial("intro")`): Python may go there. */
    val mentioned: Set<String> = emptySet(),
) {
    private val byName = nodes.associateBy { it.kind to it.name }

    fun label(name: String): RenpyFlowNode? = byName[RenpyFlowNodeKind.LABEL to name]

    fun incoming(node: RenpyFlowNode) = edges.filter { it.to === node }
    fun outgoing(node: RenpyFlowNode) = edges.filter { it.from === node }

    /** Labels no edge leads to, other than the ones Ren'Py enters itself and ones named in a string. */
    fun unreached(): List<RenpyFlowNode> {
        val targets = edges.mapTo(HashSet()) { it.to }
        return nodes.filter { it.kind == RenpyFlowNodeKind.LABEL && !it.isEntry && it !in targets && it.name !in mentioned }
    }

    /** A label nothing leads to but whose name is in a string: reached from Python, probably. */
    fun fromPython(node: RenpyFlowNode): Boolean =
        node.kind == RenpyFlowNodeKind.LABEL && !node.isEntry && node.name in mentioned && edges.none { it.to === node }

    /** The graph in Graphviz DOT. */
    fun toDot(): String = buildString {
        append("digraph story {\n  rankdir=TB;\n  node [shape=box, style=rounded];\n")
        for (n in nodes) {
            val shape = if (n.kind == RenpyFlowNodeKind.SCREEN) ", shape=component" else if (n.isEntry) ", penwidth=2" else ""
            append("  ").append(quote(id(n))).append(" [label=").append(quote(n.name + if (n.dialogueLines > 0) "\\n${n.dialogueLines} lines" else "")).append(shape).append("];\n")
        }
        for (e in edges) {
            val style = when (e.kind) {
                RenpyFlowEdgeKind.CALL -> "style=dashed"
                RenpyFlowEdgeKind.FALLTHROUGH -> "style=dotted"
                RenpyFlowEdgeKind.ACTION -> "color=purple"
                else -> "style=solid"
            }
            append("  ").append(quote(id(e.from))).append(" -> ").append(quote(id(e.to))).append(" [").append(style)
            e.caption?.let { append(", label=").append(quote(it)) }
            append("];\n")
        }
        append("}\n")
    }

    private fun id(n: RenpyFlowNode) = (if (n.kind == RenpyFlowNodeKind.SCREEN) "screen " else "") + n.name
    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\\\\n", "\\n") + "\""

    companion object {
        /** The project's graph, rebuilt after any change to PSI. */
        fun of(project: Project): RenpyFlowGraph = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(build(project), PsiModificationTracker.MODIFICATION_COUNT)
        }

        private val STRING_NAME = Regex("""(["'])([A-Za-z_][A-Za-z_0-9.]*)\1""")

        private val ACTION = Regex("""\b(?:Jump|Call|Start|renpy\.jump|renpy\.call|renpy\.call_in_new_context|renpy\.invoke_in_new_context|renpy\.jump_out_of_context|ui\.jumps|ui\.callsinnewcontext)\(\s*[rRuU]?(["'])([A-Za-z_.][A-Za-z_0-9.]*)\1""")

        fun build(project: Project): RenpyFlowGraph {
            val psiManager = PsiManager.getInstance(project)
            val files = FileTypeIndex.getFiles(RenpyFileType, GlobalSearchScope.projectScope(project))
                .filter { !isTranslationFile(it) }
                .sortedBy { it.path }
                .mapNotNull { psiManager.findFile(it) }
            val nodes = LinkedHashMap<Pair<RenpyFlowNodeKind, String>, RenpyFlowNode>()
            // Labels first, so edges can name them.
            for (file in files) {
                for (decl in PsiTreeUtil.findChildrenOfType(file, RenpyDeclaration::class.java)) {
                    val kind = when {
                        isNodeLabel(decl) -> RenpyFlowNodeKind.LABEL
                        decl.kind == RenpyDeclKind.SCREEN -> RenpyFlowNodeKind.SCREEN
                        else -> continue
                    }
                    val name = decl.name?.let { if (kind == RenpyFlowNodeKind.LABEL) RenpyPsiUtil.fullLabelName(decl, it) else it } ?: continue
                    val (lines, words) = if (kind == RenpyFlowNodeKind.LABEL) dialogueOf(decl) else 0 to 0
                    nodes.putIfAbsent(kind to name, RenpyFlowNode(name, kind, file.virtualFile, decl.textRange.startOffset, lines, words))
                }
            }
            val edges = ArrayList<RenpyFlowEdge>()
            val mentioned = HashSet<String>()
            fun label(name: String) = nodes[RenpyFlowNodeKind.LABEL to name]
            for (file in files) {
                val vf = file.virtualFile
                // jump / call statements
                for (ref in PsiTreeUtil.findChildrenOfType(file, RenpyReferenceElement::class.java)) {
                    if (ref.kind != RenpyRefKind.LABEL) continue
                    val statement = ref.parent ?: continue
                    val kind = when (statement.node.elementType) {
                        RenpyElementTypes.JUMP -> RenpyFlowEdgeKind.JUMP
                        RenpyElementTypes.CALL -> RenpyFlowEdgeKind.CALL
                        else -> continue
                    }
                    val from = owner(statement, nodes) ?: continue
                    val to = label(RenpyPsiUtil.fullLabelName(ref, ref.refName)) ?: continue
                    val choice = PsiTreeUtil.findFirstParent(statement) { it.node?.elementType == RenpyElementTypes.MENU_CHOICE }
                        ?.takeIf { owner(it, nodes) === from }
                    edges += RenpyFlowEdge(
                        from, to, if (choice != null && kind == RenpyFlowEdgeKind.JUMP) RenpyFlowEdgeKind.CHOICE else kind,
                        choice?.let { captionOf(it) }, isConditional(statement, choice), vf, statement.textRange.startOffset,
                    )
                }
                // Jump("x") and friends, in screens and Python
                val text = file.viewProvider.contents
                for (m in ACTION.findAll(text)) {
                    val at = file.findElementAt(m.range.first) ?: continue
                    if (at is PsiComment) continue
                    val from = owner(at, nodes) ?: continue
                    val to = label(m.groupValues[2]) ?: continue
                    edges += RenpyFlowEdge(from, to, RenpyFlowEdgeKind.ACTION, null, false, vf, m.range.first)
                }
                // falling through from one label into the next
                fallThrough(file, nodes, edges)
                // label names in strings
                for (m in STRING_NAME.findAll(text)) {
                    val name = m.groupValues[2]
                    if (nodes.containsKey(RenpyFlowNodeKind.LABEL to name)) mentioned += name
                }
            }
            val unique = edges.distinctBy { listOf(it.from, it.to, it.kind, it.caption) }
            // A screen is part of the story only when it sends the player to a label.
            val screensInStory = unique.mapTo(HashSet()) { it.from }
            val kept = nodes.values.filter { it.kind == RenpyFlowNodeKind.LABEL || it in screensInStory }
            return RenpyFlowGraph(kept, unique, mentioned)
        }

        /** A label of its own: not `call x from y` or `menu name:`, which only mark a statement. */
        private fun isNodeLabel(decl: RenpyDeclaration): Boolean {
            if (decl.kind != RenpyDeclKind.LABEL) return false
            val parentType = decl.parent?.node?.elementType
            return parentType != RenpyElementTypes.CALL && parentType != RenpyElementTypes.MENU
        }

        /** The label or screen [element] is in. */
        private fun owner(element: PsiElement, nodes: Map<Pair<RenpyFlowNodeKind, String>, RenpyFlowNode>): RenpyFlowNode? {
            var e: PsiElement? = element
            while (e != null && e !is PsiFile) {
                if (e is RenpyDeclaration) {
                    if (isNodeLabel(e)) return e.name?.let { nodes[RenpyFlowNodeKind.LABEL to RenpyPsiUtil.fullLabelName(e, it)] }
                    if (e.kind == RenpyDeclKind.SCREEN) return e.name?.let { nodes[RenpyFlowNodeKind.SCREEN to it] }
                }
                e = e.parent
            }
            return null
        }

        private fun isConditional(statement: PsiElement, stopAt: PsiElement?): Boolean {
            var e = statement.parent
            while (e != null && e !is PsiFile && e !== stopAt && e !is RenpyDeclaration) {
                val t = e.node.elementType
                if (t == RenpyElementTypes.IF || t == RenpyElementTypes.WHILE) return true
                e = e.parent
            }
            return false
        }

        private fun captionOf(choice: PsiElement): String {
            val header = choice.text.substringBefore('\n').trim()
            val literal = Regex("""^[rRuU]?(["'])((?:\\.|(?!\1).)*)\1""").find(header)?.groupValues?.get(2) ?: header.removeSuffix(":")
            return literal.replace("\\\"", "\"").replace("\\'", "'")
        }

        /** Say statements and words in [label]'s own block (not in labels nested in it). */
        private fun dialogueOf(label: RenpyDeclaration): Pair<Int, Int> {
            var lines = 0
            var words = 0
            fun walk(e: PsiElement) {
                var c = e.firstChild
                while (c != null) {
                    if (c is RenpyDeclaration && isNodeLabel(c)) { c = c.nextSibling; continue }
                    if (c.node.elementType == RenpyElementTypes.SAY) {
                        lines++
                        words += com.github.enerccio.renpy.translation.SayCode.parse(c.text)?.what?.let { RenpyDialogueText.wordCount(it) } ?: 0
                    } else if (c.firstChild != null) walk(c)
                    c = c.nextSibling
                }
            }
            label.children.filter { it.node.elementType == RenpyElementTypes.BLOCK }.forEach { walk(it) }
            return lines to words
        }

        private fun statements(parent: PsiElement): List<PsiElement> =
            parent.children.filter { it !is PsiWhiteSpace && it !is PsiComment && it.node.elementType != RenpyElementTypes.BLOCK }

        private fun block(statement: PsiElement): List<PsiElement> =
            statement.children.filter { it.node.elementType == RenpyElementTypes.BLOCK }.flatMap { statements(it) }

        /** Whether running [statements] never reaches their end (they end in jump/return, or a menu or if whose every way does). */
        private fun terminates(statements: List<PsiElement>): Boolean {
            val last = statements.lastOrNull() ?: return false
            return when (last.node.elementType) {
                RenpyElementTypes.JUMP, RenpyElementTypes.RETURN -> true
                RenpyElementTypes.MENU -> {
                    val choices = block(last).filter { it.node.elementType == RenpyElementTypes.MENU_CHOICE }
                    choices.isNotEmpty() && choices.all { terminates(block(it)) }
                }
                RenpyElementTypes.IF -> {
                    // An if/elif/else chain: the statements before it in the same list.
                    val index = statements.lastIndex
                    var start = index
                    while (start > 0 && statements[start].node.elementType == RenpyElementTypes.IF &&
                        RenpyFlowNodeHelper.word(statements[start]) != "if") start--
                    val chain = statements.subList(start, index + 1)
                    RenpyFlowNodeHelper.word(chain.last()) == "else" && chain.all { terminates(block(it)) }
                }
                else -> false
            }
        }

        private fun fallThrough(file: PsiFile, nodes: Map<Pair<RenpyFlowNodeKind, String>, RenpyFlowNode>, edges: MutableList<RenpyFlowEdge>) {
            fun scan(list: List<PsiElement>) {
                for ((i, s) in list.withIndex()) {
                    if (s is RenpyDeclaration && isNodeLabel(s)) {
                        scan(block(s))
                        if (terminates(block(s))) continue
                        val from = s.name?.let { nodes[RenpyFlowNodeKind.LABEL to RenpyPsiUtil.fullLabelName(s, it)] } ?: continue
                        // Statements after the label's block run next, up to the next label.
                        var j = i + 1
                        while (j < list.size) {
                            val next = list[j]
                            if (next is RenpyDeclaration && isNodeLabel(next)) {
                                val to = next.name?.let { nodes[RenpyFlowNodeKind.LABEL to RenpyPsiUtil.fullLabelName(next, it)] }
                                if (to != null) edges += RenpyFlowEdge(from, to, RenpyFlowEdgeKind.FALLTHROUGH, null, false, file.virtualFile, next.textRange.startOffset)
                                break
                            }
                            val type = next.node.elementType
                            if (type == RenpyElementTypes.JUMP || type == RenpyElementTypes.RETURN) break
                            if (next is RenpyDeclaration) break // init-time declarations end the script part
                            j++
                        }
                    }
                }
            }
            scan(statements(file))
        }
    }
}

internal object RenpyFlowNodeHelper {
    fun word(statement: PsiElement): String? = Regex("""^\s*([A-Za-z_]+)""").find(statement.text)?.groupValues?.get(1)
}

/** Counting words of dialogue as Ren'Py's launcher does: text tags and substitutions are not words. */
object RenpyDialogueText {
    fun plain(what: String): String = what
        // `{{` and `[[` are a literal brace and bracket: keep them out of the way of the tags.
        .replace("{{", "\u0001").replace("[[", "\u0002")
        .replace(Regex("""\{[^{}]*\}"""), " ")
        .replace(Regex("""\[[^\[\]]*\]"""), " x ")
        .replace('\u0001', '{').replace('\u0002', '[')

    fun wordCount(what: String): Int = plain(what).split(Regex("""\s+""")).count { it.any(Char::isLetterOrDigit) }
}

/**
 * A label that no jump, call, menu choice, fall-through or screen action leads to, and that Ren'Py
 * does not enter itself. Off by default: Python can still reach it with a computed name.
 */
class RenpyUnreachedLabelInspection : com.intellij.codeInspection.LocalInspectionTool() {
    override fun buildVisitor(holder: com.intellij.codeInspection.ProblemsHolder, isOnTheFly: Boolean): com.intellij.psi.PsiElementVisitor {
        if (isTranslationFile(holder.file.virtualFile)) return com.intellij.psi.PsiElementVisitor.EMPTY_VISITOR
        val graph = RenpyFlowGraph.of(holder.project)
        val unreached = graph.unreached().filter { it.file == holder.file.virtualFile }.mapTo(HashSet()) { it.offset }
        if (unreached.isEmpty()) return com.intellij.psi.PsiElementVisitor.EMPTY_VISITOR
        return object : com.intellij.psi.PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is RenpyDeclaration || element.textRange.startOffset !in unreached) return
                val id = element.nameIdentifier ?: return
                holder.registerProblem(id, "Nothing leads to label '${element.name}'", com.intellij.codeInspection.ProblemHighlightType.LIKE_UNUSED_SYMBOL)
            }
        }
    }
}
