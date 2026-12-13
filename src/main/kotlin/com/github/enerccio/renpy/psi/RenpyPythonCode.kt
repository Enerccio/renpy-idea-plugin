package com.github.enerccio.renpy.psi

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.LiteralTextEscaper
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.util.PsiTreeUtil

/**
 * Python source inside a Ren'Py file: the body of a `python:` block or the code after `$`.
 * Hosts injected Python (see [com.github.enerccio.renpy.python.RenpyPythonInjector]).
 *
 * A block's text starts at its first statement, so its first line carries no indentation while
 * the following lines keep the block's full indentation ([baseIndent] columns).
 */
class RenpyPythonCode(node: ASTNode) : ASTWrapperPsiElement(node), PsiLanguageInjectionHost,
    // Ren'Py's Python is the script's own code, not a fragment in another language: no tinted
    // background (it covered whole blocks, from each line's indentation, and their last line break).
    com.intellij.psi.impl.source.tree.injected.InjectionBackgroundSuppressor {
    /** `$ code` or a `define`/`default` value, rather than a block. */
    val isLine: Boolean get() = parent?.node?.elementType == RenpyElementTypes.PYTHON_LINE || isValue

    /** The value of a `define` or `default`. */
    val isValue: Boolean get() = parent is RenpyDeclaration

    /**
     * For a `define`/`default` value: the Python before it that makes it a statement, from the
     * name to the operator (`e = `, `config.name = `, `x += `).
     */
    val valuePrefix: String?
        get() {
            val decl = parent as? RenpyDeclaration ?: return null
            val name = decl.nameIdentifier ?: return null
            return containingFile.viewProvider.contents.subSequence(name.textRange.startOffset, textRange.startOffset)
                .toString().replace(Regex("\\s+"), " ")
        }

    /** The column the block's code starts at (0 for a `$` line, which is one line anyway). */
    val baseIndent: Int
        get() {
            val text = containingFile.viewProvider.contents
            var i = textRange.startOffset - 1
            var col = 0
            while (i >= 0 && text[i] != '\n') {
                col += if (text[i] == '\t') 8 else 1
                i--
            }
            return if (isLine) 0 else col
        }

    /**
     * The parts of this element that are Python source, one per line, each without the block's
     * indentation and including its line break.
     */
    fun pythonLineRanges(): List<TextRange> {
        val text = text
        val indent = baseIndent
        val result = mutableListOf<TextRange>()
        var lineStart = 0
        var first = true
        while (lineStart <= text.length) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) text.length else nl + 1
            var start = lineStart
            if (!first) {
                var skipped = 0
                while (start < lineEnd && skipped < indent && (text[start] == ' ' || text[start] == '\t')) {
                    skipped += if (text[start] == '\t') 8 else 1
                    start++
                }
            }
            if (lineEnd > start || first) result += TextRange(start, lineEnd)
            first = false
            if (nl < 0) break
            lineStart = nl + 1
        }
        return result
    }

    override fun isValidHost(): Boolean = true

    override fun updateText(text: String): PsiLanguageInjectionHost {
        val dummy = when {
            isValue -> "define " + (valuePrefix ?: "_ = ") + text + "\n"
            isLine -> "$$text\n"
            else -> "init python:\n" + " ".repeat(baseIndent) + text + "\n"
        }
        val file = RenpyElementFactory.createFile(project, dummy)
        val replacement = PsiTreeUtil.findChildOfType(file, RenpyPythonCode::class.java)
            ?: throw IllegalStateException("Could not re-parse Python code")
        return replace(replacement) as RenpyPythonCode
    }

    override fun createLiteralTextEscaper(): LiteralTextEscaper<out PsiLanguageInjectionHost> =
        LiteralTextEscaper.createSimple(this)
}
