package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * What the scene is at a place in a script: the `scene`, `show` and `hide` statements that set it
 * up, as the script reads from the last `scene` before it. Only the path to the place counts:
 * statements in an `if` or `menu` branch (or another block) the place is not in are left out;
 * labels are read one after the other, as a story falls through them.
 */
object RenpyScenePlan {
    /** A statement: [line] (1-based) and [text], dedented, its ATL block included. */
    data class Statement(val element: PsiElement, val line: Int, val text: String, val kind: String)

    private val TYPES = setOf(RenpyElementTypes.SCENE, RenpyElementTypes.SHOW, RenpyElementTypes.HIDE)
    private val SCREEN = Regex("""^(show|hide)\s+screen\b""")

    /** The statements that set up the scene at [offset] (on its line or before), from the last `scene`. */
    fun statementsAt(file: PsiFile, offset: Int): List<Statement> {
        val text = file.text
        val lineEnd = text.indexOf('\n', offset.coerceIn(0, text.length)).let { if (it < 0) text.length else it }
        val all = PsiTreeUtil.collectElements(file) { it.node?.elementType in TYPES }
            .filter { it.textRange.startOffset <= lineEnd && onPath(it, offset) }
            .filter { !SCREEN.containsMatchIn(it.text) }
        val from = all.indexOfLast { it.node.elementType == RenpyElementTypes.SCENE }.coerceAtLeast(0)
        return all.drop(from).map { e ->
            Statement(e, StringUtil.offsetToLineNumber(text, e.textRange.startOffset) + 1, dedent(e, text), e.text.substringBefore(' ').trim())
        }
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

    private val POSITION_LINE = Regex("""^(?:\s*(?:xpos|ypos|pos)\s+(?:\([^)]*\)|[^\s(]+))+\s*$""")

    /**
     * [statement] (as the script has it, from its keyword; later lines with their indentation) with
     * its position set to [xpos], [ypos]: a line of its ATL block that only sets the position is
     * replaced, or one is put first in the block (made if there is none). The block is applied
     * over the `at` list, and the anchor stays the image's.
     */
    fun withPosition(statement: String, indent: String, xpos: String, ypos: String): String {
        val lines = statement.lines()
        val header = lines.first()
        val property = "xpos $xpos ypos $ypos"
        val headerCode = header.substringBefore(" #").trimEnd()
        if (headerCode.endsWith(":")) {
            val body = lines.drop(1)
            val first = body.indexOfFirst { it.isNotBlank() }
            if (first >= 0) {
                val blockIndent = body[first].takeWhile { it == ' ' || it == '\t' }
                val replace = body.indexOfFirst { it.startsWith(blockIndent) && !it.startsWith("$blockIndent ") && POSITION_LINE.matches(it) }
                val newBody = body.toMutableList()
                if (replace >= 0) newBody[replace] = blockIndent + property else newBody.add(first, blockIndent + property)
                return (listOf(header) + newBody).joinToString("\n")
            }
            return listOf(header, "$indent    $property").joinToString("\n")
        }
        val comment = header.substring(headerCode.length)
        return listOf("$headerCode:$comment", "$indent    $property").joinToString("\n") +
            (if (lines.size > 1) "\n" + lines.drop(1).joinToString("\n") else "")
    }

    /** A position as a fraction of the screen, short: 0.31, 1.0. */
    fun fraction(px: Double, size: Int): String {
        val v = Math.round(px / size * 1000.0) / 1000.0
        return if (v == Math.floor(v)) "%.1f".format(java.util.Locale.ROOT, v) else v.toString()
    }
}
