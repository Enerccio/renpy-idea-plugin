package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.spellchecker.inspections.PlainTextSplitter
import com.intellij.spellchecker.tokenizer.SpellcheckingStrategy
import com.intellij.spellchecker.tokenizer.TokenConsumer
import com.intellij.spellchecker.tokenizer.Tokenizer

/**
 * Spell checking of what the player reads: dialogue, menu choices and menu captions, and comments.
 * Names, file names, image names and code are left alone, and so are text tags (`{b}`, `{w=0.5}`),
 * interpolations (`[name]`) and escapes inside the text.
 */
class RenpySpellcheckingStrategy : SpellcheckingStrategy() {
    override fun getTokenizer(element: PsiElement): Tokenizer<*> {
        if (element is PsiComment) return super.getTokenizer(element)
        if (element.node?.elementType != RenpyTokenTypes.STRING || element.firstChild != null) return EMPTY_TOKENIZER
        return if (isPlayerText(element)) RenpyTextTokenizer else EMPTY_TOKENIZER
    }

    companion object {
        /** The dialogue string of a say statement (not a speaker given as a string), or a menu choice's caption. */
        fun isPlayerText(string: PsiElement): Boolean {
            val statement = string.parent ?: return false
            // Strings after the arguments or a `with`/`id` clause are not the text.
            val strings = generateSequence(statement.firstChild) { it.nextSibling }
                .takeWhile { it.node.elementType != RenpyTokenTypes.LPAR && it.text != "with" && it.text != "id" }
                .filter { it.node.elementType == RenpyTokenTypes.STRING }.toList()
            return when (statement.node.elementType) {
                RenpyElementTypes.SAY -> strings.lastOrNull() === string
                RenpyElementTypes.MENU_CHOICE -> strings.firstOrNull() === string
                else -> false
            }
        }
    }
}

/** Ren'Py text without its tags, interpolations and escapes. */
object RenpyTextTokenizer : Tokenizer<PsiElement>() {
    override fun tokenize(element: PsiElement, consumer: TokenConsumer) {
        for (range in textRanges(element.text)) consumer.consumeToken(element, element.text, false, 0, range, PlainTextSplitter.getInstance())
    }

    /** The parts of a string literal that are words the player reads. */
    fun textRanges(literal: String): List<TextRange> {
        val quote = Regex("""^[rRuU]?("{3}|'{3}|`{3}|"|'|`)""").find(literal) ?: return emptyList()
        val start = quote.range.last + 1
        val end = (literal.length - quote.groupValues[1].length).coerceAtLeast(start)
        val result = ArrayList<TextRange>()
        var from = start
        var i = start
        fun cut(to: Int) {
            if (to > from) result += TextRange(from, to)
        }
        while (i < end) {
            val c = literal[i]
            when {
                c == '\\' -> { cut(i); i += 2; from = i }
                // `{{` and `[[` are a literal brace and bracket.
                (c == '{' || c == '[') && i + 1 < end && literal[i + 1] == c -> { cut(i); i += 2; from = i }
                c == '{' || c == '[' -> {
                    cut(i)
                    val close = literal.indexOf(if (c == '{') '}' else ']', i + 1).let { if (it < 0 || it >= end) end - 1 else it }
                    i = close + 1
                    from = i
                }
                else -> i++
            }
        }
        cut(end)
        return result
    }
}
