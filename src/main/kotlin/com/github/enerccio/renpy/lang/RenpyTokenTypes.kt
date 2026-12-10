package com.github.enerccio.renpy.lang

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

class RenpyTokenType(debugName: String) : IElementType(debugName, RenpyLanguage) {
    override fun toString(): String = "RenpyTokenType." + super.toString()
}

object RenpyTokenTypes {
    @JvmField val FILE = IFileElementType(RenpyLanguage)

    @JvmField val WHITE_SPACE: IElementType = TokenType.WHITE_SPACE
    @JvmField val BAD_CHARACTER: IElementType = TokenType.BAD_CHARACTER

    @JvmField val COMMENT = RenpyTokenType("COMMENT")
    @JvmField val STRING = RenpyTokenType("STRING")
    @JvmField val NUMBER = RenpyTokenType("NUMBER")
    @JvmField val KEYWORD = RenpyTokenType("KEYWORD")
    @JvmField val PY_KEYWORD = RenpyTokenType("PY_KEYWORD")
    @JvmField val IDENTIFIER = RenpyTokenType("IDENTIFIER")
    @JvmField val OPERATOR = RenpyTokenType("OPERATOR")
    @JvmField val COLON = RenpyTokenType("COLON")
    @JvmField val COMMA = RenpyTokenType("COMMA")
    @JvmField val DOT = RenpyTokenType("DOT")
    @JvmField val DOLLAR = RenpyTokenType("DOLLAR")
    @JvmField val LPAR = RenpyTokenType("LPAR")
    @JvmField val RPAR = RenpyTokenType("RPAR")
    @JvmField val LBRACKET = RenpyTokenType("LBRACKET")
    @JvmField val RBRACKET = RenpyTokenType("RBRACKET")
    @JvmField val LBRACE = RenpyTokenType("LBRACE")
    @JvmField val RBRACE = RenpyTokenType("RBRACE")

    @JvmField val COMMENTS = TokenSet.create(COMMENT)
    @JvmField val STRINGS = TokenSet.create(STRING)

    /** Words that start or shape Ren'Py statements, ATL and screen language. */
    val RENPY_KEYWORDS: Set<String> = setOf(
        "label", "jump", "call", "return", "menu", "scene", "show", "hide", "with", "at", "as",
        "behind", "onlayer", "zorder", "expression", "define", "default", "image", "init", "python",
        "early", "offset", "hide", "transform", "screen", "style", "is", "pause", "play", "stop",
        "queue", "voice", "nvl", "window", "auto", "translate", "old", "new", "strings", "from",
        "use", "has", "key", "on", "block", "parallel", "choice", "repeat", "contains", "function",
        "time", "camera", "layeredimage", "always", "group", "attribute", "testcase", "rpy",
        "monologue", "fadeout", "fadein", "loop", "noloop", "volume", "showif", "timer", "fixed",
    )

    /** Python keywords, highlighted in `$` lines, python blocks and expressions. */
    val PY_KEYWORDS: Set<String> = setOf(
        "False", "None", "True", "and", "assert", "async", "await", "break", "class", "continue",
        "def", "del", "elif", "else", "except", "finally", "for", "global", "if", "import",
        "in", "lambda", "nonlocal", "not", "or", "pass", "raise", "try", "while", "yield",
    )
}
