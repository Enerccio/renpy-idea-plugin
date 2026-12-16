package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * What the ATL preview animates at a place in a script:
 * - in a `transform`: the transform on an image ([SAMPLE], Ren'Py's silhouette, unless another is picked);
 * - in an `image` with an ATL block: that image;
 * - in a `layeredimage`: that image, with the attribute at the caret (`attribute happy`) if any;
 * - elsewhere in a label: the scene there, as [RenpyScenePlan] sets it up, from the last statement.
 * Definitions are sent as the editor has them, so edits show without saving.
 */
object RenpyAtlPlan {
    const val SAMPLE = "ide_atl_sample"
    private const val BACKGROUND = "ide_atl_background"
    private const val IDE = "<ide>"

    enum class Kind { TRANSFORM, IMAGE, SCENE }

    private val ATTRIBUTE = Regex("""^\s*attribute\s+(\w+)""")

    /** A statement to run: [file] relative to the game's base (or `<ide>`), [line] 1-based. */
    data class Step(val file: String, val line: Int, val text: String)

    /**
     * [transition]: the expression of a transition played from the scene of the first [old]
     * statements to the scene of them all (see [RenpyScenePlan.transitionAt]).
     */
    data class Plan(
        val kind: Kind, val title: String, val line: Int, val definitions: List<Step>, val statements: List<Step>,
        val transition: String? = null, val old: Int = 0,
    ) {
        /** Equal plans animate the same. */
        val key: String get() = (definitions + statements).joinToString("\u0000") { "${it.line}:${it.text}" } + "\u0000$transition:$old"
    }

    /** The plan at [offset] of [file] ([relative] its name as Ren'Py knows it), or null. */
    fun at(file: PsiFile, offset: Int, relative: String, sample: String = SAMPLE): Plan? {
        val text = file.text
        fun lineOf(o: Int) = StringUtil.offsetToLineNumber(text, o) + 1
        val leaf = file.findElementAt(offset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
        var decl = PsiTreeUtil.getParentOfType(leaf, RenpyDeclaration::class.java, false)
        while (decl != null && decl.kind != RenpyDeclKind.TRANSFORM && decl.kind != RenpyDeclKind.IMAGE && decl.kind != RenpyDeclKind.LABEL) {
            decl = PsiTreeUtil.getParentOfType(decl, RenpyDeclaration::class.java, true)
        }
        val background = Step(IDE, 1, "scene $BACKGROUND")
        when (decl?.kind) {
            RenpyDeclKind.TRANSFORM -> {
                val name = decl.name ?: return null
                val definition = Step(relative, lineOf(decl.textRange.startOffset), RenpyScenePlan.dedent(decl, text))
                return Plan(Kind.TRANSFORM, "transform $name", definition.line, listOf(definition),
                    listOf(background, Step(IDE, 1, "show ${sample.ifBlank { SAMPLE }} at $name")))
            }
            RenpyDeclKind.IMAGE -> {
                val name = decl.name ?: return null
                val header = decl.text.lineSequence().first().substringBefore(" #").trimEnd()
                if (!header.endsWith(":")) return null
                val definition = Step(relative, lineOf(decl.textRange.startOffset), RenpyScenePlan.dedent(decl, text))
                if (header.startsWith("layeredimage")) {
                    // The attribute the caret is on, as `show eileen happy` would pick it.
                    val line = StringUtil.offsetToLineNumber(text, offset)
                    val lineText = text.lines().getOrNull(line).orEmpty()
                    val attribute = ATTRIBUTE.find(lineText)?.groupValues?.get(1)
                    val shown = if (attribute != null) "$name $attribute" else name
                    return Plan(Kind.IMAGE, "layeredimage $shown", definition.line, listOf(definition), listOf(background, Step(IDE, 1, "show $shown")))
                }
                return Plan(Kind.IMAGE, "image $name", definition.line, listOf(definition), listOf(background, Step(IDE, 1, "show $name")))
            }
            else -> {
                if (decl == null) return null
                val all = RenpyScenePlan.statementsAt(file, offset, fromLastScene = false)
                if (all.isEmpty()) return null
                val transition = RenpyScenePlan.transitionAt(all, offset)
                // From the last `scene`; for a transition, from the last one its old scene has.
                val lastScene = all.indexOfLast { it.kind == "scene" }.coerceAtLeast(0)
                val from = if (transition == null) lastScene
                else minOf(lastScene, all.subList(0, transition.old).indexOfLast { it.kind == "scene" }.coerceAtLeast(0))
                // The camera statements before it come first: a `scene` keeps the camera.
                val statements = RenpyScenePlan.from(all, from)
                val cameras = statements.size - (all.size - from)
                val title = if (transition != null) "${transition.expression} at line ${statements.last().line}" else "the scene at line ${lineOf(offset)}"
                val definitions = RenpyScenePlan.definitions(file).map { (line, t) -> Step(relative, line, t) }
                return Plan(Kind.SCENE, title, statements.last().line, definitions,
                    statements.map { Step(relative, it.line, it.text) }, transition?.expression,
                    if (transition == null) 0 else transition.old - from + cameras)
            }
        }
    }
}
