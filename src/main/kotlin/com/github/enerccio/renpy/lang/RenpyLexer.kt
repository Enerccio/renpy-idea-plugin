package com.github.enerccio.renpy.lang

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType

/**
 * Flat, restartable lexer for highlighting. Every token boundary is a restart point (state 0).
 * Strings may span lines, as in Ren'Py (`e "a long\n    line"`); an unterminated one stops at
 * the next blank line so a quote being typed does not swallow the whole file. Statement
 * structure (indentation, blocks) is left to [RenpyParser].
 */
class RenpyLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var endOffset = 0
    private var tokenStart = 0
    private var tokenEnd = 0
    private var tokenType: IElementType? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.endOffset = endOffset
        this.tokenStart = startOffset
        this.tokenEnd = startOffset
        locateToken()
    }

    override fun getState(): Int = 0
    override fun getTokenType(): IElementType? = tokenType
    override fun getTokenStart(): Int = tokenStart
    override fun getTokenEnd(): Int = tokenEnd
    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = endOffset

    override fun advance() {
        tokenStart = tokenEnd
        locateToken()
    }

    private fun at(i: Int): Char = if (i < endOffset) buffer[i] else '\u0000'

    private fun locateToken() {
        if (tokenStart >= endOffset) {
            tokenType = null
            tokenEnd = endOffset
            return
        }
        val c = buffer[tokenStart]
        var i = tokenStart + 1
        tokenType = when {
            c.isWhitespace() -> {
                while (i < endOffset && buffer[i].isWhitespace()) i++
                RenpyTokenTypes.WHITE_SPACE
            }
            // A backslash at the end of a line joins it with the next one.
            c == '\\' && (at(tokenStart + 1) == '\n' || (at(tokenStart + 1) == '\r' && at(tokenStart + 2) == '\n')) -> {
                i = if (at(tokenStart + 1) == '\r') tokenStart + 3 else tokenStart + 2
                RenpyTokenTypes.WHITE_SPACE
            }
            c == '#' -> {
                while (i < endOffset && buffer[i] != '\n') i++
                RenpyTokenTypes.COMMENT
            }
            isQuote(c) -> {
                i = scanString(tokenStart)
                RenpyTokenTypes.STRING
            }
            isStringPrefix(tokenStart) -> {
                i = scanString(prefixEnd(tokenStart))
                RenpyTokenTypes.STRING
            }
            c.isDigit() || (c == '.' && at(tokenStart + 1).isDigit()) -> {
                while (i < endOffset && (buffer[i].isLetterOrDigit() || buffer[i] == '_' || buffer[i] == '.' ||
                        ((buffer[i] == '+' || buffer[i] == '-') && (buffer[i - 1] == 'e' || buffer[i - 1] == 'E')))) i++
                RenpyTokenTypes.NUMBER
            }
            c.isLetter() || c == '_' -> {
                while (i < endOffset && (buffer[i].isLetterOrDigit() || buffer[i] == '_')) i++
                val word = buffer.subSequence(tokenStart, i).toString()
                when (word) {
                    in RenpyTokenTypes.PY_KEYWORDS -> RenpyTokenTypes.PY_KEYWORD
                    in RenpyTokenTypes.RENPY_KEYWORDS -> RenpyTokenTypes.KEYWORD
                    else -> RenpyTokenTypes.IDENTIFIER
                }
            }
            c == ':' -> RenpyTokenTypes.COLON
            c == ',' -> RenpyTokenTypes.COMMA
            c == '.' -> RenpyTokenTypes.DOT
            c == '$' -> RenpyTokenTypes.DOLLAR
            c == '(' -> RenpyTokenTypes.LPAR
            c == ')' -> RenpyTokenTypes.RPAR
            c == '[' -> RenpyTokenTypes.LBRACKET
            c == ']' -> RenpyTokenTypes.RBRACKET
            c == '{' -> RenpyTokenTypes.LBRACE
            c == '}' -> RenpyTokenTypes.RBRACE
            c in OPERATOR_CHARS -> {
                while (i < endOffset && buffer[i] in OPERATOR_CHARS) i++
                RenpyTokenTypes.OPERATOR
            }
            else -> RenpyTokenTypes.BAD_CHARACTER
        }
        tokenEnd = i
    }

    private fun isQuote(c: Char) = c == '"' || c == '\'' || c == '`'

    /** r"...", f'...', rb"..." and similar Python string prefixes. */
    private fun isStringPrefix(start: Int): Boolean {
        var i = start
        while (i < endOffset && i - start < 2 && buffer[i].lowercaseChar() in "rbuf") i++
        return i > start && i < endOffset && (buffer[i] == '"' || buffer[i] == '\'') &&
            (start == 0 || !(buffer[start - 1].isLetterOrDigit() || buffer[start - 1] == '_'))
    }

    private fun prefixEnd(start: Int): Int {
        var i = start
        while (buffer[i] != '"' && buffer[i] != '\'') i++
        return i
    }

    /** Scans a string starting at the opening quote; returns the offset after it. */
    private fun scanString(quoteAt: Int): Int {
        val q = buffer[quoteAt]
        val triple = at(quoteAt + 1) == q && at(quoteAt + 2) == q
        var i = quoteAt + if (triple) 3 else 1
        while (i < endOffset) {
            val ch = buffer[i]
            when {
                ch == '\\' -> i += 2
                triple && ch == q && at(i + 1) == q && at(i + 2) == q -> return i + 3
                !triple && ch == q -> return i + 1
                !triple && ch == '\n' && blankLineFollows(i) -> return i
                else -> i++
            }
        }
        return endOffset
    }

    /** True if the line after the newline at [nl] is empty or only whitespace. */
    private fun blankLineFollows(nl: Int): Boolean {
        var j = nl + 1
        while (j < endOffset && (buffer[j] == ' ' || buffer[j] == '\t' || buffer[j] == '\r')) j++
        return j >= endOffset || buffer[j] == '\n'
    }

    private companion object {
        const val OPERATOR_CHARS = "+-*/%=<>!&|^~@;?"
    }
}
