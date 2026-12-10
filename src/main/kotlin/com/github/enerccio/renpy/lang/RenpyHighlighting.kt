package com.github.enerccio.renpy.lang

import com.github.enerccio.renpy.RenpyIcons
import com.intellij.lang.BracePair
import com.intellij.lang.Commenter
import com.intellij.lang.PairedBraceMatcher
import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Default
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType
import javax.swing.Icon

object RenpyColors {
    val KEYWORD = createTextAttributesKey("RENPY_KEYWORD", Default.KEYWORD)
    val PY_KEYWORD = createTextAttributesKey("RENPY_PY_KEYWORD", Default.KEYWORD)
    val STRING = createTextAttributesKey("RENPY_STRING", Default.STRING)
    val NUMBER = createTextAttributesKey("RENPY_NUMBER", Default.NUMBER)
    val COMMENT = createTextAttributesKey("RENPY_COMMENT", Default.LINE_COMMENT)
    val IDENTIFIER = createTextAttributesKey("RENPY_IDENTIFIER", Default.IDENTIFIER)
    val OPERATOR = createTextAttributesKey("RENPY_OPERATOR", Default.OPERATION_SIGN)
    val PUNCTUATION = createTextAttributesKey("RENPY_PUNCTUATION", Default.COMMA)
    val BRACES = createTextAttributesKey("RENPY_BRACES", Default.PARENTHESES)
    val DOLLAR = createTextAttributesKey("RENPY_DOLLAR", Default.METADATA)
    val BAD_CHARACTER = createTextAttributesKey("RENPY_BAD_CHARACTER", HighlighterColors.BAD_CHARACTER)
}

class RenpySyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = RenpyLexer()

    override fun getTokenHighlights(tokenType: IElementType?): Array<TextAttributesKey> = pack(
        when (tokenType) {
            RenpyTokenTypes.KEYWORD -> RenpyColors.KEYWORD
            RenpyTokenTypes.PY_KEYWORD -> RenpyColors.PY_KEYWORD
            RenpyTokenTypes.STRING -> RenpyColors.STRING
            RenpyTokenTypes.NUMBER -> RenpyColors.NUMBER
            RenpyTokenTypes.COMMENT -> RenpyColors.COMMENT
            RenpyTokenTypes.OPERATOR -> RenpyColors.OPERATOR
            RenpyTokenTypes.COLON, RenpyTokenTypes.COMMA, RenpyTokenTypes.DOT -> RenpyColors.PUNCTUATION
            RenpyTokenTypes.LPAR, RenpyTokenTypes.RPAR, RenpyTokenTypes.LBRACKET, RenpyTokenTypes.RBRACKET,
            RenpyTokenTypes.LBRACE, RenpyTokenTypes.RBRACE -> RenpyColors.BRACES
            RenpyTokenTypes.DOLLAR -> RenpyColors.DOLLAR
            RenpyTokenTypes.BAD_CHARACTER -> RenpyColors.BAD_CHARACTER
            else -> null
        },
    )
}

class RenpySyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        RenpySyntaxHighlighter()
}

class RenpyCommenter : Commenter {
    override fun getLineCommentPrefix(): String = "# "
    override fun getBlockCommentPrefix(): String? = null
    override fun getBlockCommentSuffix(): String? = null
    override fun getCommentedBlockCommentPrefix(): String? = null
    override fun getCommentedBlockCommentSuffix(): String? = null
}

class RenpyBraceMatcher : PairedBraceMatcher {
    override fun getPairs(): Array<BracePair> = PAIRS
    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean = true
    override fun getCodeConstructStart(file: com.intellij.psi.PsiFile?, openingBraceOffset: Int): Int = openingBraceOffset

    private companion object {
        val PAIRS = arrayOf(
            BracePair(RenpyTokenTypes.LPAR, RenpyTokenTypes.RPAR, false),
            BracePair(RenpyTokenTypes.LBRACKET, RenpyTokenTypes.RBRACKET, false),
            BracePair(RenpyTokenTypes.LBRACE, RenpyTokenTypes.RBRACE, false),
        )
    }
}

class RenpyColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = RenpyIcons.RENPY
    override fun getHighlighter(): SyntaxHighlighter = RenpySyntaxHighlighter()
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null
    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName(): String = "Ren'Py"

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = arrayOf(
        AttributesDescriptor("Ren'Py keyword", RenpyColors.KEYWORD),
        AttributesDescriptor("Python keyword", RenpyColors.PY_KEYWORD),
        AttributesDescriptor("String", RenpyColors.STRING),
        AttributesDescriptor("Number", RenpyColors.NUMBER),
        AttributesDescriptor("Comment", RenpyColors.COMMENT),
        AttributesDescriptor("Operator", RenpyColors.OPERATOR),
        AttributesDescriptor("Punctuation", RenpyColors.PUNCTUATION),
        AttributesDescriptor("Braces", RenpyColors.BRACES),
        AttributesDescriptor("Python line marker ($)", RenpyColors.DOLLAR),
        AttributesDescriptor("Bad character", RenpyColors.BAD_CHARACTER),
    )

    override fun getDemoText(): String = """
        # The game starts here.
        define e = Character("Eileen", color="#c8ffc8")
        default affection = 0

        label start:
            scene bg room with dissolve
            show eileen happy at left
            e "You've created a new Ren'Py game."
            menu:
                "Say hello":
                    $ affection += 1
                    jump hello
            return

        init python:
            def bump(n=1):
                return n * 2.5
    """.trimIndent()
}
