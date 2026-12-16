package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * What the scene is at a place in a script: the `scene`, `show`, `hide` and `camera` statements
 * that set it up, as the script reads from the last `scene` before it (and the `camera`
 * statements before that, which a `scene` keeps). Only the path to the place counts:
 * statements in an `if` or `menu` branch (or another block) the place is not in are left out;
 * labels are read one after the other, as a story falls through them.
 */
object RenpyScenePlan {
    /**
     * A statement: [line] (1-based) and [text], dedented, its ATL block included; [kind] its
     * keyword (`scene`, `show`, `hide`, `with`, `camera`). [pauseBefore]: the game waited for the player
     * (dialogue, a menu, `pause`) between the statement before it and this one.
     */
    data class Statement(val element: PsiElement, val line: Int, val text: String, val kind: String, val pauseBefore: Boolean = false)

    private val TYPES = setOf(RenpyElementTypes.SCENE, RenpyElementTypes.SHOW, RenpyElementTypes.HIDE, RenpyElementTypes.WITH)
    private val SCREEN = Regex("""^(show|hide)\s+screen\b""")
    private val PAUSE = Regex("""^(pause\b|call\s+screen\b)""")
    private val CAMERA = Regex("""^camera\b""")
    private val KEYWORD = Regex("""^\w+""")

    /** Whether [e] is a statement the scene is made of. */
    private fun shapes(e: PsiElement): Boolean =
        e.node?.elementType in TYPES || (e.node?.elementType == RenpyElementTypes.GENERIC && CAMERA.containsMatchIn(e.text))

    /** Whether [e] waits for the player: dialogue, a menu, `pause`, `call screen`. */
    private fun waits(e: PsiElement): Boolean = when (e.node?.elementType) {
        RenpyElementTypes.SAY, RenpyElementTypes.MENU -> true
        RenpyElementTypes.GENERIC, RenpyElementTypes.CALL -> PAUSE.containsMatchIn(e.text)
        else -> false
    }

    /**
     * The statements that set up the scene at [offset] (on its line or before), from the last
     * `scene` (with [fromLastScene]; else all of the file's on the way).
     */
    fun statementsAt(file: PsiFile, offset: Int, fromLastScene: Boolean = true): List<Statement> {
        val text = file.text
        val lineEnd = text.indexOf('\n', offset.coerceIn(0, text.length)).let { if (it < 0) text.length else it }
        val elements = PsiTreeUtil.collectElements(file) { shapes(it) || waits(it) }
            .filter { it.textRange.startOffset <= lineEnd && onPath(it, offset) }
            .filter { !SCREEN.containsMatchIn(it.text) }
        val all = ArrayList<Statement>()
        var paused = false
        for (e in elements) {
            if (!shapes(e)) {
                paused = true
                continue
            }
            all += Statement(e, StringUtil.offsetToLineNumber(text, e.textRange.startOffset) + 1, dedent(e, text),
                KEYWORD.find(e.text)?.value.orEmpty(), paused)
            paused = false
        }
        if (!fromLastScene) return all
        return from(all, all.indexOfLast { it.kind == "scene" }.coerceAtLeast(0))
    }

    /** [all] from index [from], after the `camera` statements before it: a `scene` keeps the camera. */
    fun from(all: List<Statement>, from: Int): List<Statement> = all.take(from).filter { it.kind == "camera" } + all.drop(from)

    /**
     * The `image` (`layeredimage` too) and `transform` statements of [file], dedented with their
     * lines: run before the scene, so edits to them show without saving.
     */
    fun definitions(file: PsiFile): List<Pair<Int, String>> {
        val text = file.text
        return PsiTreeUtil.findChildrenOfType(file, RenpyDeclaration::class.java)
            .filter { it.kind == RenpyDeclKind.IMAGE || it.kind == RenpyDeclKind.TRANSFORM }
            .filter { PsiTreeUtil.getParentOfType(it, RenpyDeclaration::class.java, true) == null }
            .map { (StringUtil.offsetToLineNumber(text, it.textRange.startOffset) + 1) to dedent(it, text) }
    }

    /** A transition to play: [expression] (`dissolve`), from the scene the first [old] statements set up. */
    data class Transition(val expression: String, val old: Int)

    private val WITH_CLAUSE = Regex("""\swith\s+(.+?)\s*:?\s*$""")

    /** The `with` clause of a `scene`/`show`/`hide` statement's first line, or null. */
    fun withClause(statement: Statement): String? {
        if (statement.kind == "with") return null
        val header = statement.text.lineSequence().first().substringBefore(" #")
        return WITH_CLAUSE.find(header)?.groupValues?.get(1)?.trim()
    }

    /**
     * The transition the last of [statements] plays when [offset] is in it: a `with` statement, or
     * a statement with a `with` clause (`with None` plays none). Its old scene is as Ren'Py has it:
     * for a clause, the scene just before the statement; for a `with` statement, the scene when the
     * game last waited for the player or last played a transition.
     */
    fun transitionAt(statements: List<Statement>, offset: Int): Transition? {
        val last = statements.lastOrNull() ?: return null
        val range = last.element.textRange
        if (offset < range.startOffset || offset > range.endOffset) return null
        val index = statements.size - 1
        val expression: String
        val old: Int
        if (last.kind == "with") {
            expression = last.text.lineSequence().first().substringBefore(" #").removePrefix("with").trim()
            var k = if (last.pauseBefore) index else 0
            for (i in 0 until index) {
                val s = statements[i]
                if (s.kind == "with" || withClause(s) != null) k = maxOf(k, i + 1)
                if (s.pauseBefore) k = maxOf(k, i)
            }
            old = k
        } else {
            expression = withClause(last) ?: return null
            old = index
        }
        if (expression.isEmpty() || expression == "None") return null
        return Transition(expression, old)
    }

    /** Whether every block [e] is in either holds [offset] or is a label's own (read in order). */
    private fun onPath(e: PsiElement, offset: Int): Boolean {
        var p = e.parent
        while (p != null && p !is PsiFile) {
            if (p.node.elementType == RenpyElementTypes.BLOCK && !p.textRange.containsOffset(offset)) {
                val owner = p.parent
                if (!(owner is RenpyDeclaration && owner.kind == RenpyDeclKind.LABEL)) return false
            }
            p = p.parent
        }
        return true
    }

    /** The statement's text with its own indentation taken off every line. */
    internal fun dedent(e: PsiElement, text: String): String {
        val start = e.textRange.startOffset
        val indent = start - (text.lastIndexOf('\n', start - 1) + 1)
        return e.text.trimEnd().lines().mapIndexed { i, l ->
            if (i == 0) l else l.drop(l.takeWhile { it == ' ' || it == '\t' }.length.coerceAtMost(indent))
        }.joinToString("\n")
    }

    /** Transform properties: a block line made of these only sets them, as the block starts. */
    private val PROPERTIES = setOf(
        "pos", "xpos", "ypos", "anchor", "xanchor", "yanchor", "align", "xalign", "yalign", "xcenter", "ycenter",
        "xycenter", "offset", "xoffset", "yoffset", "zoom", "xzoom", "yzoom", "rotate", "rotate_pad", "transform_anchor",
        "alpha", "additive", "around", "alignaround", "angle", "radius", "anchoraround", "anchorangle", "anchorradius",
        "crop", "crop_relative", "corner1", "corner2", "size", "xsize", "ysize", "xysize", "fit", "subpixel",
        "zpos", "zzoom", "matrixcolor", "matrixtransform", "matrixanchor", "blur", "nearest", "perspective",
        "point_to", "orientation", "xrotate", "yrotate", "zrotate", "mesh", "mesh_pad", "shader", "blend",
        "xpan", "ypan", "xtile", "ytile", "delay", "events", "fps", "show_cancels_hide", "gl_depth",
    )
    private val PAIR = Regex("""(\w+)\s+(\([^()]*(?:\([^()]*\)[^()]*)*\)|[^\s()]+)""")

    /** A line's `name value` pairs, when it is made of properties only. */
    private fun propertyPairs(code: String): List<Pair<String, String>>? {
        var rest = code.trim()
        if (rest.isEmpty()) return null
        val pairs = ArrayList<Pair<String, String>>()
        while (rest.isNotEmpty()) {
            val m = PAIR.matchAt(rest, 0) ?: return null
            if (m.groupValues[1] !in PROPERTIES) return null
            pairs += m.groupValues[1] to m.groupValues[2]
            rest = rest.substring(m.range.last + 1).trimStart()
        }
        return pairs
    }

    /**
     * [statement] (as the script has it, from its keyword; later lines with their indentation)
     * with [property] (`zoom 1.5`) set as its ATL block starts. The block's opening lines (the
     * properties before anything that takes time) lose what they set of [group]; [keep] says what
     * stays of one (`xalign 1.0` keeps `xanchor 1.0`). [property] takes the first such line's
     * place, or goes first in the block, which is made if there is none. The block is applied
     * over the `at` list.
     */
    fun withProperty(
        statement: String, indent: String, group: Set<String>, property: String,
        keep: (String, String) -> String? = { _, _ -> null },
    ): String {
        val lines = statement.lines()
        val header = lines.first()
        val headerCode = header.substringBefore(" #").trimEnd()
        if (headerCode.endsWith(":")) {
            val body = lines.drop(1)
            val first = body.indexOfFirst { it.isNotBlank() }
            if (first >= 0) {
                val blockIndent = body[first].takeWhile { it == ' ' || it == '\t' }
                val newBody = body.toMutableList<String?>()
                var placed = false
                for (i in first until body.size) {
                    val line = body[i]
                    if (line.isBlank() || line.trimStart().startsWith("#") || line.startsWith("$blockIndent ") || line.startsWith("$blockIndent\t")) continue
                    val code = line.substringBefore(" #")
                    val comment = line.substring(code.length)
                    val pairs = propertyPairs(code) ?: break
                    if (pairs.none { it.first in group }) continue
                    val rest = pairs.flatMap { (n, v) -> if (n in group) listOfNotNull(keep(n, v)) else listOf("$n $v") }
                    newBody[i] = when {
                        !placed -> blockIndent + (listOf(property) + rest).joinToString(" ") + comment
                        rest.isEmpty() && comment.isBlank() -> null
                        else -> blockIndent + rest.joinToString(" ") + comment
                    }
                    placed = true
                }
                if (!placed) newBody.add(first, blockIndent + property)
                return (listOf(header) + newBody.filterNotNull()).joinToString("\n")
            }
            return listOf(header, "$indent    $property").joinToString("\n")
        }
        val comment = header.substring(headerCode.length)
        return listOf("$headerCode:$comment", "$indent    $property").joinToString("\n") +
            (if (lines.size > 1) "\n" + lines.drop(1).joinToString("\n") else "")
    }

    private val POSITION = setOf("pos", "xpos", "ypos", "align", "xalign", "yalign", "xcenter", "ycenter", "xycenter")

    /**
     * [statement] with its position set to [xpos], [ypos] (see [withProperty]): what set the
     * position before goes, but the anchor it set stays (`xalign 1.0` leaves `xanchor 1.0`).
     */
    fun withPosition(statement: String, indent: String, xpos: String, ypos: String): String =
        withProperty(statement, indent, POSITION, "xpos $xpos ypos $ypos") { name, value ->
            when (name) {
                "xalign" -> "xanchor $value"
                "yalign" -> "yanchor $value"
                "align" -> "anchor $value"
                "xcenter" -> "xanchor 0.5"
                "ycenter" -> "yanchor 0.5"
                "xycenter" -> "anchor (0.5, 0.5)"
                else -> null
            }
        }

    /** [statement] zoomed by [zoom] as its block starts (`xzoom`/`yzoom` stay, and multiply it). */
    fun withZoom(statement: String, indent: String, zoom: Double): String =
        withProperty(statement, indent, setOf("zoom"), "zoom " + short(zoom, 1000.0))

    /** [statement] turned [degrees] clockwise as its block starts. */
    fun withRotate(statement: String, indent: String, degrees: Double): String =
        withProperty(statement, indent, setOf("rotate"), "rotate " + short(degrees, 1.0))

    private fun short(v: Double, precision: Double): String {
        val r = Math.round(v * precision) / precision
        return if (r == Math.floor(r)) "%.1f".format(java.util.Locale.ROOT, r) else r.toString()
    }

    /** A position as a fraction of the screen, short: 0.31, 1.0. */
    fun fraction(px: Double, size: Int): String {
        val v = Math.round(px / size * 1000.0) / 1000.0
        return if (v == Math.floor(v)) "%.1f".format(java.util.Locale.ROOT, v) else v.toString()
    }
}
