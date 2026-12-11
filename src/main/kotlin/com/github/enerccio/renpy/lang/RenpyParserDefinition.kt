package com.github.enerccio.renpy.lang

import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyDeclarationElementType
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyFileStubType
import com.github.enerccio.renpy.psi.RenpyNameElement
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.github.enerccio.renpy.psi.RenpyReferenceElementType
import com.github.enerccio.renpy.psi.RenpyStatement

class RenpyFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, RenpyLanguage) {
    override fun getFileType(): FileType = RenpyFileType
    override fun toString(): String = "Ren'Py file"
}

class RenpyParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = RenpyLexer()
    override fun createParser(project: Project?): PsiParser = RenpyParser()
    override fun getFileNodeType(): IFileElementType = RenpyFileStubType
    override fun getCommentTokens(): TokenSet = RenpyTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = RenpyTokenTypes.STRINGS

    override fun createElement(node: ASTNode): PsiElement = when (val type = node.elementType) {
        is RenpyDeclarationElementType -> RenpyDeclaration(node)
        is RenpyReferenceElementType -> RenpyReferenceElement(node)
        RenpyElementTypes.NAME -> RenpyNameElement(node)
        RenpyElementTypes.PYTHON_CODE -> RenpyPythonCode(node)
        RenpyElementTypes.LABEL_STRING, RenpyElementTypes.SCREEN_STRING, RenpyElementTypes.IMAGE_STRING -> com.github.enerccio.renpy.resolve.RenpyNameString(node)
        else -> RenpyStatement(node)
    }

    override fun createFile(viewProvider: FileViewProvider): PsiFile = RenpyFile(viewProvider)
}
