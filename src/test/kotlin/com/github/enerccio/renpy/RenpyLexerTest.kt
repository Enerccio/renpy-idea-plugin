package com.github.enerccio.renpy

import com.github.enerccio.renpy.lang.RenpyLexer
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyLexerTest : BasePlatformTestCase() {
    private fun lex(text: String): List<Pair<String, String>> {
        val lexer = RenpyLexer()
        lexer.start(text, 0, text.length, 0)
        val out = mutableListOf<Pair<String, String>>()
        while (lexer.tokenType != null) {
            val type = lexer.tokenType.toString().removePrefix("RenpyTokenType.")
            if (type != "WHITE_SPACE") out += type to text.substring(lexer.tokenStart, lexer.tokenEnd)
            lexer.advance()
        }
        return out
    }

    fun testStatementsAndPython() {
        assertEquals(
            listOf(
                "KEYWORD" to "label", "IDENTIFIER" to "start", "COLON" to ":",
                "KEYWORD" to "show", "IDENTIFIER" to "eileen", "IDENTIFIER" to "happy", "KEYWORD" to "at", "IDENTIFIER" to "left",
                "IDENTIFIER" to "e", "STRING" to "\"Hi, {b}you{/b}!\"",
                "DOLLAR" to "$", "IDENTIFIER" to "x", "OPERATOR" to "+=", "NUMBER" to "1.5", "COMMENT" to "# done",
            ),
            lex("label start:\n    show eileen happy at left\n    e \"Hi, {b}you{/b}!\"\n    \$ x += 1.5 # done\n"),
        )
    }

    fun testStringsAreRestartableAndBounded() {
        // Strings span lines; an unterminated one stops at a blank line.
        assertEquals(listOf("STRING" to "\"two\n  lines\""), lex("\"two\n  lines\""))
        assertEquals(listOf("STRING" to "\"open\nmore", "IDENTIFIER" to "next"), lex("\"open\nmore\n\nnext"))
        assertEquals(listOf("STRING" to "\"\"\"a\n\"b\"\n\"\"\"", "IDENTIFIER" to "z"), lex("\"\"\"a\n\"b\"\n\"\"\" z"))
        assertEquals(listOf("STRING" to "r'\\d+'", "STRING" to "f\"{x}\""), lex("r'\\d+' f\"{x}\""))
        assertEquals(listOf("STRING" to "'it\\'s'"), lex("'it\\'s'"))
    }

    fun testPythonKeywordsAndBrackets() {
        assertEquals(
            listOf("PY_KEYWORD" to "if", "IDENTIFIER" to "a", "PY_KEYWORD" to "and", "PY_KEYWORD" to "not",
                "IDENTIFIER" to "f", "LPAR" to "(", "LBRACKET" to "[", "RBRACKET" to "]", "RPAR" to ")", "COLON" to ":"),
            lex("if a and not f([]):"),
        )
    }

    fun testEveryOffsetIsCovered() {
        val text = "init python:\n    def f(n=1):\n        return n * 2 ¤ 'x\n"
        val lexer = RenpyLexer()
        lexer.start(text, 0, text.length, 0)
        var expected = 0
        while (lexer.tokenType != null) {
            assertEquals(expected, lexer.tokenStart)
            assertTrue(lexer.tokenEnd > lexer.tokenStart)
            expected = lexer.tokenEnd
            lexer.advance()
        }
        assertEquals(text.length, expected)
    }
}
