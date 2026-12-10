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

    // Semantic (annotator) colors
    val LABEL_DECLARATION = createTextAttributesKey("RENPY_LABEL_DECLARATION", Default.FUNCTION_DECLARATION)
    val LABEL_REFERENCE = createTextAttributesKey("RENPY_LABEL_REFERENCE", Default.FUNCTION_CALL)
    val SCREEN_NAME = createTextAttributesKey("RENPY_SCREEN_NAME", Default.CLASS_NAME)
    val IMAGE_NAME = createTextAttributesKey("RENPY_IMAGE_NAME", Default.STATIC_FIELD)
    val CHARACTER = createTextAttributesKey("RENPY_CHARACTER", Default.INSTANCE_FIELD)
    val TRANSFORM_NAME = createTextAttributesKey("RENPY_TRANSFORM_NAME", Default.STATIC_METHOD)
    val STYLE_NAME = createTextAttributesKey("RENPY_STYLE_NAME", Default.METADATA)
    val STORE_NAME = createTextAttributesKey("RENPY_STORE_NAME", Default.GLOBAL_VARIABLE)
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
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = mapOf(
        "label" to RenpyColors.LABEL_DECLARATION,
        "jump" to RenpyColors.LABEL_REFERENCE,
        "screen" to RenpyColors.SCREEN_NAME,
        "image" to RenpyColors.IMAGE_NAME,
        "who" to RenpyColors.CHARACTER,
        "transform" to RenpyColors.TRANSFORM_NAME,
        "style" to RenpyColors.STYLE_NAME,
        "store" to RenpyColors.STORE_NAME,
    )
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
        AttributesDescriptor("Names//Label declaration", RenpyColors.LABEL_DECLARATION),
        AttributesDescriptor("Names//Label reference", RenpyColors.LABEL_REFERENCE),
        AttributesDescriptor("Names//Screen", RenpyColors.SCREEN_NAME),
        AttributesDescriptor("Names//Image", RenpyColors.IMAGE_NAME),
        AttributesDescriptor("Names//Character", RenpyColors.CHARACTER),
        AttributesDescriptor("Names//Transform or transition", RenpyColors.TRANSFORM_NAME),
        AttributesDescriptor("Names//Style", RenpyColors.STYLE_NAME),
        AttributesDescriptor("Names//Define, default and store variable", RenpyColors.STORE_NAME),
    )

    override fun getDemoText(): String = """
        # The game starts here.
        define <store>e</store> = Character("Eileen", color="#c8ffc8")
        default <store>affection</store> = 0
        image <image>eileen happy</image> = "eileen_happy.png"
        style <style>big</style> is <style>default</style>:
            size 40

        label <label>start</label>:
            scene <image>bg room</image> with <transform>dissolve</transform>
            show <image>eileen happy</image> at <transform>left</transform>
            <who>e</who> "You've created a new Ren'Py game."
            call screen <screen>hud</screen>
            menu:
                "Say hello":
                    $ affection += 1
                    jump <jump>hello</jump>
            return

        init python:
            def bump(n=1):
                return n * 2.5
    """.trimIndent()
}
