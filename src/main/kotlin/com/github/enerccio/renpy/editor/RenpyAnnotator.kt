package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyColors
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyNameElement
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.psi.PsiElement

/** Colors declared and referenced names by what they are; purely syntactic (no resolve). */
class RenpyAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val key: TextAttributesKey = when (element) {
            is RenpyNameElement -> when ((element.parent as? RenpyDeclaration)?.kind) {
                RenpyDeclKind.LABEL -> RenpyColors.LABEL_DECLARATION
                RenpyDeclKind.SCREEN -> RenpyColors.SCREEN_NAME
                RenpyDeclKind.IMAGE -> RenpyColors.IMAGE_NAME
                RenpyDeclKind.TRANSFORM -> RenpyColors.TRANSFORM_NAME
                RenpyDeclKind.STYLE -> RenpyColors.STYLE_NAME
                RenpyDeclKind.DEFINE, RenpyDeclKind.DEFAULT ->
                    if ((element.parent as RenpyDeclaration).isCharacter) RenpyColors.CHARACTER else RenpyColors.STORE_NAME
                RenpyDeclKind.PYTHON, null -> return
            }
            is RenpyReferenceElement -> when (element.kind) {
                RenpyRefKind.LABEL -> RenpyColors.LABEL_REFERENCE
                RenpyRefKind.SCREEN -> RenpyColors.SCREEN_NAME
                RenpyRefKind.IMAGE -> RenpyColors.IMAGE_NAME
                RenpyRefKind.CHARACTER -> RenpyColors.CHARACTER
                RenpyRefKind.TRANSFORM, RenpyRefKind.TRANSITION -> RenpyColors.TRANSFORM_NAME
                RenpyRefKind.STYLE -> RenpyColors.STYLE_NAME
            }
            else -> return
        }
        holder.newSilentAnnotation(HighlightSeverity.INFORMATION).textAttributes(key).create()
    }
}
