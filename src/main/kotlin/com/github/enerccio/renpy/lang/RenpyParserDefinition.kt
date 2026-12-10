package com.github.enerccio.renpy.lang

import com.intellij.extapi.psi.ASTWrapperPsiElement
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

class RenpyFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, RenpyLanguage) {
    override fun getFileType(): FileType = RenpyFileType
    override fun toString(): String = "Ren'Py file"
}

/** v0.1: a flat tree (file → tokens). The statement parser arrives in v0.2. */
class RenpyParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = RenpyLexer()

    override fun createParser(project: Project?): PsiParser = PsiParser { root, builder ->
        val marker = builder.mark()
        while (!builder.eof()) builder.advanceLexer()
        marker.done(root)
        builder.treeBuilt
    }

    override fun getFileNodeType(): IFileElementType = RenpyTokenTypes.FILE
    override fun getCommentTokens(): TokenSet = RenpyTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = RenpyTokenTypes.STRINGS
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = RenpyFile(viewProvider)
}
