package com.github.enerccio.renpy.lang

import com.github.enerccio.renpy.psi.RenpyElementTypes as E
import com.github.enerccio.renpy.psi.RenpyStubTypes as S
import com.github.enerccio.renpy.lang.RenpyTokenTypes as T
import com.github.enerccio.renpy.resolve.RenpyNameCalls
import com.github.enerccio.renpy.resolve.RenpyNameKind
import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.lang.WhitespacesBinders
import com.intellij.psi.tree.IElementType

/**
 * Statement parser for Ren'Py script.
 *
 * Ren'Py is line- and indentation-based: a logical line ends at a newline outside brackets
 * (or a backslash continuation), and a line ending in `:` opens a block made of the following
 * lines that are indented deeper. The lexer is flat, so lines and indentation are read from
 * the original text around token offsets.
 *
 * Each block is parsed in a context that decides how its lines are read: script, ATL, screen
 * language, style properties, menu choices, opaque Python, or "generic" for creator-defined
 * statements. Unknown statements are never errors; only indentation problems and a missing
 * block after `:` are.
 */
class RenpyParser : PsiParser {
    private enum class Ctx { SCRIPT, MENU, ATL, SCREEN, STYLE, GENERIC, PYTHON }

    private lateinit var b: PsiBuilder
    private lateinit var text: CharSequence
    private var depth = 0
    private var lastToken: IElementType? = null
    private var lastTokenText: String = ""

    /** Whether a token of the current logical line has been consumed (the line start is not its end). */
    private var inLine = false

    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        b = builder
        text = builder.originalText
        val file = b.mark()
        parseStatements(-1, Ctx.SCRIPT)
        while (!b.eof()) advance() // unreachable in practice: indent -1 accepts every line
        file.done(root)
        return b.treeBuilt
    }

    // ---- low level -------------------------------------------------------------------------

    private fun tokenText(): String = b.tokenText ?: ""
    private fun at(type: IElementType): Boolean = b.tokenType == type
    private fun atWord(vararg words: String): Boolean = isWordToken() && tokenText() in words
    private fun isWordToken(): Boolean =
        b.tokenType == T.IDENTIFIER || b.tokenType == T.KEYWORD || b.tokenType == T.PY_KEYWORD

    private fun advance() {
        when (b.tokenType) {
            T.LPAR, T.LBRACKET, T.LBRACE -> depth++
            T.RPAR, T.RBRACKET, T.RBRACE -> if (depth > 0) depth--
        }
        // `Jump("x")`, `Show("x")`, ... outside Python code (screen actions): the string names a label or a screen.
        val nameString = if (!inPython && b.tokenType == T.STRING && lastToken == T.LPAR) RenpyNameCalls.kindOf(calleeBeforeParen) else null
        when (b.tokenType) {
            T.IDENTIFIER, T.KEYWORD, T.PY_KEYWORD -> callee = if (lastToken == T.DOT && callee.isNotEmpty()) "$callee.${tokenText()}" else tokenText()
            T.DOT -> {}
            T.LPAR -> { calleeBeforeParen = callee; callee = "" }
            else -> callee = ""
        }
        lastToken = b.tokenType
        lastTokenText = tokenText()
        inLine = true
        if (nameString != null) {
            val m = b.mark()
            b.advanceLexer()
            m.done(
                when (nameString) {
                    RenpyNameKind.SCREEN -> E.SCREEN_STRING
                    RenpyNameKind.IMAGE -> E.IMAGE_STRING
                    RenpyNameKind.LABEL -> E.LABEL_STRING
                },
            )
        } else {
            b.advanceLexer()
        }
    }

    /** Inside Python code, which has references of its own. */
    private var inPython = false
    /** The dotted name just read, and the one read before the last `(`. */
    private var callee = ""
    private var calleeBeforeParen = ""

    /** True if [offset] is the first non-blank character of a physical line that is not a continuation. */
    private fun isLineStart(offset: Int): Boolean {
        var i = offset - 1
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
        if (i < 0) return true
        if (text[i] != '\n') return false
        var j = i - 1
        if (j >= 0 && text[j] == '\r') j--
        return !(j >= 0 && text[j] == '\\')
    }

    private fun indentAt(offset: Int): Int {
        var i = offset - 1
        var col = 0
        while (i >= 0 && text[i] != '\n') {
            col += if (text[i] == '\t') 8 else 1
            i--
        }
        return col
    }

    /** At the end of the current logical line (call after consuming at least one token of it). */
    private fun atLineEnd(): Boolean = b.eof() || (inLine && depth == 0 && isLineStart(b.currentOffset))

    private fun startLine() {
        inLine = false
        depth = 0
        lastToken = null
        lastTokenText = ""
    }

    private fun consumeRestOfLine() {
        while (!atLineEnd()) advance()
    }

    /** Skips a bracketed group starting at the current `(`/`[`/`{`. */
    private fun skipGroup() {
        val start = depth
        advance()
        while (!b.eof() && depth > start) advance()
    }

    // ---- blocks ----------------------------------------------------------------------------

    private fun parseStatements(parentIndent: Int, ctx: Ctx) {
        var blockIndent = -1
        while (!b.eof()) {
            val indent = indentAt(b.currentOffset)
            if (indent <= parentIndent) return
            if (blockIndent < 0) {
                blockIndent = indent
                // Ren'Py: "Unexpected indentation at start of file."
                if (parentIndent < 0 && indent > 0) indentError("Unexpected indentation at start of file")
            } else if (indent > blockIndent) {
                indentError("Unexpected indentation")
            } else if (indent < blockIndent) {
                indentError("Indentation does not match any outer block")
            }
            startLine()
            val before = b.currentOffset
            parseStatement(ctx, indent)
            if (b.currentOffset == before) advance() // never loop on a statement that consumed nothing
        }
    }

    /** An empty error placed at the start of the offending line rather than the end of the previous one. */
    private fun indentError(message: String) {
        val m = b.mark()
        m.error(message)
        m.setCustomEdgeTokenBinders(WhitespacesBinders.GREEDY_RIGHT_BINDER, WhitespacesBinders.GREEDY_RIGHT_BINDER)
    }

    /** Ends a statement's header line; if it ends in `:`, parses the indented block in [childCtx]. */
    private fun finishStatement(marker: PsiBuilder.Marker, type: IElementType, indent: Int, childCtx: Ctx, emptyBlockOk: Boolean = false) {
        consumeRestOfLine()
        if (lastToken == T.COLON) {
            if (!b.eof() && indentAt(b.currentOffset) > indent) {
                val block = b.mark()
                if (childCtx == Ctx.PYTHON) parsePythonBody(indent) else parseStatements(indent, childCtx)
                block.done(E.BLOCK)
            } else if (!emptyBlockOk) {
                b.error("Expected an indented block")
            }
        }
        marker.done(type)
    }

    /**
     * Python block bodies are opaque, except that names bound at the block's own indentation
     * (`x = ...`, `def x`, `class x`) become store declarations.
     */
    private fun parsePythonBody(headerIndent: Int) {
        val code = b.mark()
        inPython = true
        var baseIndent = -1
        startLine()
        while (!b.eof()) {
            val lineStart = depth == 0 && isLineStart(b.currentOffset)
            if (lineStart) {
                val indent = indentAt(b.currentOffset)
                if (indent <= headerIndent) break
                if (baseIndent < 0) baseIndent = indent
                if (indent == baseIndent && declarePythonName()) continue
            }
            advance()
        }
        inPython = false
        code.done(E.PYTHON_CODE)
    }

    /** At the start of a python line: `name = ...`, `def name`, `class name`. */
    private fun declarePythonName(): Boolean {
        if (atWord("def", "class")) {
            advance()
            if (b.tokenType != T.IDENTIFIER) return true
            val decl = b.mark()
            val name = b.mark()
            advance()
            name.done(E.NAME)
            decl.done(S.PYTHON_DEF)
            return true
        }
        if (b.tokenType != T.IDENTIFIER) return false
        val probe = b.mark()
        advance()
        val isAssign = b.tokenType == T.OPERATOR && tokenText() == "="
        probe.rollbackTo()
        if (!isAssign) return false
        val decl = b.mark()
        val name = b.mark()
        advance()
        name.done(E.NAME)
        consumeRestOfLine()
        decl.done(S.PYTHON_DEF)
        return true
    }

    // ---- statements ------------------------------------------------------------------------

    private fun parseStatement(ctx: Ctx, indent: Int) {
        if (at(T.DOLLAR)) return parsePythonLine(storeNames = ctx != Ctx.SCREEN)
        when (ctx) {
            Ctx.SCRIPT -> parseScriptStatement(indent)
            Ctx.MENU -> parseMenuLine(indent)
            Ctx.SCREEN -> parseScreenStatement(indent)
            Ctx.ATL -> parseGeneric(indent, Ctx.ATL)
            Ctx.STYLE -> parseGeneric(indent, Ctx.STYLE)
            Ctx.GENERIC -> parseGenericLine(indent)
            Ctx.PYTHON -> parseGeneric(indent, Ctx.PYTHON)
        }
    }

    private fun parseScriptStatement(indent: Int) {
        if (at(T.STRING)) return parseSay(indent, withWho = false)
        if (!isWordToken()) return parseGeneric(indent, Ctx.GENERIC)
        when (tokenText()) {
            "label" -> parseLabel(indent)
            "jump" -> parseJump(indent)
            "call" -> parseCall(indent)
            "return" -> simple(indent, E.RETURN)
            "menu" -> parseMenu(indent)
            "scene" -> parseShow(indent, E.SCENE)
            "show" -> parseShow(indent, E.SHOW)
            "hide" -> parseShow(indent, E.HIDE)
            "with" -> parseWith(indent)
            "define" -> parseDefine(indent, S.DEFINE)
            "default" -> parseDefine(indent, S.DEFAULT)
            "image" -> parseImage(indent)
            "layeredimage" -> parseLayeredImage(indent)
            "init" -> parseInit(indent)
            "python" -> parsePythonStatement(indent, b.mark())
            "transform" -> parseTransform(indent)
            "screen" -> parseScreen(indent)
            "style" -> parseStyle(indent)
            "translate" -> parseTranslate(indent)
            "if", "elif", "else" -> keywordBlock(indent, E.IF, Ctx.SCRIPT)
            "while" -> keywordBlock(indent, E.WHILE, Ctx.SCRIPT)
            "camera" -> keywordBlock(indent, E.GENERIC, Ctx.ATL)
            // `e "Hello"` / `e happy "Hello"`: the speaker is a plain name, never a statement keyword
            // (so `play music "x.ogg"` and `voice "x.ogg"` stay generic statements).
            // Ren'Py's test language has statements of its own (`click "Start"` is not dialogue).
            "testcase", "testsuite" -> parseGeneric(indent, Ctx.GENERIC)
            // Any other statement's block (a creator-defined statement such as the tutorial's
            // `example:`, registered with block="script") is read as script: dialogue and labels
            // in it are real.
            else -> if (at(T.IDENTIFIER) && lineHasString()) parseSay(indent, withWho = true) else parseGeneric(indent, Ctx.SCRIPT)
        }
    }

    private fun simple(indent: Int, type: IElementType) {
        val m = b.mark()
        advance()
        finishStatement(m, type, indent, Ctx.GENERIC)
    }

    private fun keywordBlock(indent: Int, type: IElementType, child: Ctx) {
        val m = b.mark()
        advance()
        finishStatement(m, type, indent, child)
    }

    /** Lines of unknown statements: consumed as-is, with a block in the same context. */
    private fun parseGeneric(indent: Int, child: Ctx) {
        val m = b.mark()
        advance()
        // Creator-defined statements decide for themselves whether a block may be empty.
        finishStatement(m, E.GENERIC, indent, child, emptyBlockOk = true)
    }

    private fun parseGenericLine(indent: Int) {
        if (atWord("python")) return parsePythonStatement(indent, b.mark())
        parseGeneric(indent, Ctx.GENERIC)
    }

    /**
     * `$ code`. With [storeNames], `$ name = ...` binds a store variable (as in a label), which every
     * file's Python sees; in a screen it is the screen's own.
     */
    private fun parsePythonLine(storeNames: Boolean) {
        val m = b.mark()
        advance() // $
        val code = b.mark()
        inPython = true
        if (storeNames && b.tokenType == T.IDENTIFIER) declarePythonName()
        consumeRestOfLine()
        inPython = false
        code.done(E.PYTHON_CODE)
        m.done(E.PYTHON_LINE)
    }

    /** `python [early] [hide] [in store]:` — [m] may already cover a preceding `init N`. */
    private fun parsePythonStatement(indent: Int, m: PsiBuilder.Marker, type: IElementType = E.PYTHON) {
        advance() // python
        finishStatement(m, type, indent, Ctx.PYTHON)
    }

    /** Is there a string literal on this line, outside brackets and before any `:`? (say statements) */
    private fun lineHasString(): Boolean {
        val probe = b.mark()
        val savedDepth = depth
        val savedLast = lastToken
        val savedInLine = inLine
        var found = false
        advance()
        while (!atLineEnd()) {
            if (depth == 0 && at(T.COLON)) break
            if (depth == 0 && at(T.STRING)) {
                found = true
                break
            }
            advance()
        }
        probe.rollbackTo()
        depth = savedDepth
        lastToken = savedLast
        inLine = savedInLine
        return found
    }

    // name := '.' ident | ident ('.' ident)*
    private fun parseName(type: IElementType): Boolean {
        if (!at(T.DOT) && !isWordToken()) return false
        val m = b.mark()
        if (at(T.DOT)) advance()
        if (isWordToken()) advance()
        while (at(T.DOT) && !atLineEnd()) {
            advance()
            if (isWordToken()) advance() else break
        }
        m.done(type)
        return true
    }

    private fun parseLabel(indent: Int) {
        val m = b.mark()
        advance() // label
        if (!parseName(E.NAME)) b.error("Label name expected")
        if (at(T.LPAR)) skipGroup()
        // `label a:` with nothing under it is valid: it falls through to the next statement.
        finishStatement(m, S.LABEL, indent, Ctx.SCRIPT, emptyBlockOk = true)
    }

    private fun parseJump(indent: Int) {
        val m = b.mark()
        advance() // jump
        if (!atWord("expression")) {
            if (!parseName(E.LABEL_REF)) b.error("Label name expected")
        }
        finishStatement(m, E.JUMP, indent, Ctx.GENERIC)
    }

    private fun parseCall(indent: Int) {
        val m = b.mark()
        advance() // call
        when {
            atWord("screen") -> {
                advance()
                parseName(E.SCREEN_REF)
            }
            atWord("expression") -> {}
            else -> if (!parseName(E.LABEL_REF)) b.error("Label name expected")
        }
        while (!atLineEnd()) {
            if (atWord("from") && depth == 0) {
                advance()
                // `call x from y` defines label y at this statement.
                if (isWordToken()) {
                    val decl = b.mark()
                    parseName(E.NAME)
                    decl.done(S.LABEL)
                }
            } else {
                advance()
            }
        }
        finishStatement(m, E.CALL, indent, Ctx.GENERIC)
    }

    private fun parseMenu(indent: Int) {
        val m = b.mark()
        advance() // menu
        if (isWordToken() && !at(T.COLON)) {
            // `menu name:` defines a label at the menu.
            val decl = b.mark()
            parseName(E.NAME)
            decl.done(S.LABEL)
        }
        finishStatement(m, E.MENU, indent, Ctx.MENU)
    }

    private fun parseMenuLine(indent: Int) {
        if (at(T.STRING)) {
            // A choice ends in `:`; a string line without one is the menu's caption (a say).
            val m = b.mark()
            consumeRestOfLine()
            if (lastToken == T.COLON) {
                m.rollbackTo()
                startLine()
                val choice = b.mark()
                advance()
                finishStatement(choice, E.MENU_CHOICE, indent, Ctx.SCRIPT)
                return
            }
            m.rollbackTo()
            startLine()
            return parseSay(indent, withWho = false)
        }
        parseScriptStatement(indent)
    }

    private fun parseSay(indent: Int, withWho: Boolean) {
        val m = b.mark()
        if (withWho && b.tokenType == T.IDENTIFIER) parseName(E.CHARACTER_REF)
        finishStatement(m, E.SAY, indent, Ctx.GENERIC)
    }

    private val imageStops = setOf("at", "as", "behind", "onlayer", "with", "zorder")

    private fun parseShow(indent: Int, type: IElementType) {
        val m = b.mark()
        advance() // show/scene/hide
        when {
            atWord("screen") -> {
                advance()
                if (atWord("expression")) advance() else parseName(E.SCREEN_REF)
            }
            atWord("layer", "expression") -> {}
            else -> parseImageRef()
        }
        while (!atLineEnd()) {
            if (depth == 0 && atWord("at")) {
                advance()
                parseRefList(E.TRANSFORM_REF)
            } else if (depth == 0 && atWord("with")) {
                advance()
                parseTransitionRef()
            } else if (at(T.LPAR) || at(T.LBRACKET) || at(T.LBRACE)) {
                skipGroup()
            } else {
                advance()
            }
        }
        finishStatement(m, type, indent, Ctx.ATL)
    }

    /** Image name words: identifiers, numbers and `-attr`, up to a clause keyword or `:`. */
    private fun parseImageRef() {
        if (atLineEnd() || at(T.COLON) || (isWordToken() && tokenText() in imageStops)) return
        val m = b.mark()
        var any = false
        while (!atLineEnd()) {
            val isWord = isWordToken() || at(T.NUMBER)
            val isRemoval = at(T.OPERATOR) && tokenText() == "-"
            if (isWord && tokenText() in imageStops) break
            if (!isWord && !isRemoval) break
            advance()
            any = true
        }
        if (any) m.done(E.IMAGE_REF) else m.drop()
    }

    /** `a, b(…), c` — a reference per plain name; calls are skipped past their arguments. */
    private fun parseRefList(type: IElementType) {
        while (!atLineEnd()) {
            if (b.tokenType == T.IDENTIFIER) {
                parseName(type)
                if (at(T.LPAR)) skipGroup()
            } else if (at(T.LPAR) || at(T.LBRACKET)) {
                skipGroup()
            } else {
                break
            }
            if (at(T.COMMA)) advance() else break
        }
    }

    private fun parseTransitionRef() {
        if (b.tokenType != T.IDENTIFIER) return
        val probe = b.mark()
        parseName(E.TRANSITION_REF)
        if (at(T.LPAR) || at(T.DOT)) {
            // A call such as Dissolve(1.0): not a reference to a defined transition.
            probe.rollbackTo()
            return
        }
        probe.drop()
    }

    private fun parseWith(indent: Int) {
        val m = b.mark()
        advance() // with
        parseTransitionRef()
        finishStatement(m, E.WITH, indent, Ctx.GENERIC)
    }

    /** `define|default [priority] name [op] expr` */
    private fun parseDefine(indent: Int, type: IElementType) {
        val m = b.mark()
        advance()
        skipPriority()
        if (!parseName(E.NAME)) b.error("Name expected")
        // The value is Python (`= expr`, `+= expr`, `|= expr`); it hosts injected Python.
        if (at(T.OPERATOR) && tokenText() in setOf("=", "+=", "|=")) {
            advance()
            if (!atLineEnd()) {
                val code = b.mark()
                inPython = true
                consumeRestOfLine()
                inPython = false
                code.done(E.PYTHON_CODE)
            }
        }
        finishStatement(m, type, indent, Ctx.GENERIC)
    }

    private fun skipPriority() {
        if (at(T.OPERATOR) && tokenText() == "-") advance()
        if (at(T.NUMBER)) advance()
    }

    private fun parseImageNameWords(): Boolean {
        if (!(isWordToken() || at(T.NUMBER))) return false
        val m = b.mark()
        while (!atLineEnd() && (isWordToken() || at(T.NUMBER))) advance()
        m.done(E.NAME)
        return true
    }

    private fun parseImage(indent: Int) {
        val m = b.mark()
        advance() // image
        if (!parseImageNameWords()) b.error("Image name expected")
        finishStatement(m, S.IMAGE, indent, Ctx.ATL)
    }

    private fun parseLayeredImage(indent: Int) {
        val m = b.mark()
        advance() // layeredimage
        if (!parseImageNameWords()) b.error("Image name expected")
        finishStatement(m, S.IMAGE, indent, Ctx.GENERIC)
    }

    private fun parseTransform(indent: Int) {
        val m = b.mark()
        advance()
        skipPriority()
        if (!parseName(E.NAME)) b.error("Transform name expected")
        if (at(T.LPAR)) skipGroup()
        finishStatement(m, S.TRANSFORM, indent, Ctx.ATL)
    }

    private fun parseScreen(indent: Int) {
        val m = b.mark()
        advance()
        skipPriority()
        if (!parseName(E.NAME)) b.error("Screen name expected")
        if (at(T.LPAR)) skipGroup()
        finishStatement(m, S.SCREEN, indent, Ctx.SCREEN)
    }

    private fun parseStyle(indent: Int) {
        val m = b.mark()
        advance() // style
        if (!parseName(E.NAME)) b.error("Style name expected")
        if (atWord("is")) {
            advance()
            parseName(E.STYLE_REF)
        }
        finishStatement(m, S.STYLE, indent, Ctx.STYLE)
    }

    /** `init [priority] [python …|label …|…] [:]` */
    private fun parseInit(indent: Int) {
        val m = b.mark()
        advance() // init
        skipPriority()
        when {
            atWord("python") -> return parsePythonStatement(indent, m, E.INIT)
            atWord("label") -> {
                parseLabel(indent)
                m.done(E.INIT)
                return
            }
            atWord("screen") -> {
                parseScreen(indent)
                m.done(E.INIT)
                return
            }
            atWord("transform") -> {
                parseTransform(indent)
                m.done(E.INIT)
                return
            }
            atWord("image") -> {
                parseImage(indent)
                m.done(E.INIT)
                return
            }
        }
        finishStatement(m, E.INIT, indent, Ctx.SCRIPT)
    }

    /** `translate lang id:` (script), `strings:` (old/new), `python:` or `style name:`. */
    private fun parseTranslate(indent: Int) {
        val m = b.mark()
        advance() // translate
        if (isWordToken()) advance() // language
        val ctx = when {
            atWord("python") -> Ctx.PYTHON
            atWord("strings") -> Ctx.GENERIC
            atWord("style") -> Ctx.STYLE
            else -> Ctx.SCRIPT
        }
        finishStatement(m, E.TRANSLATE, indent, ctx)
    }

    private fun parseScreenStatement(indent: Int) {
        when {
            atWord("python") -> parsePythonStatement(indent, b.mark())
            atWord("use") -> {
                val m = b.mark()
                advance()
                if (!atWord("expression")) parseName(E.SCREEN_REF)
                finishStatement(m, E.USE, indent, Ctx.SCREEN)
            }
            else -> parseGeneric(indent, Ctx.SCREEN)
        }
    }
}
