package com.github.enerccio.renpy.editor

import com.github.enerccio.renpy.lang.RenpyFile
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

class RenpyStructureViewFactory : PsiStructureViewFactory {
    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder = object : TreeBasedStructureViewBuilder() {
        override fun createStructureViewModel(editor: Editor?): StructureViewModel = RenpyStructureViewModel(psiFile, editor)
    }
}

class RenpyStructureViewModel(file: PsiFile, editor: Editor?) :
    StructureViewModelBase(file, editor, RenpyStructureElement(file)), StructureViewModel.ElementInfoProvider {
    init {
        withSorters(Sorter.ALPHA_SORTER)
        withSuitableClasses(RenpyDeclaration::class.java)
    }

    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false
    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean = false
}

/**
 * The file's declarations, nested by containment (local labels under their label). Python names
 * appear only at the top level of `init python` blocks, not inside screens or other code.
 */
class RenpyStructureElement(private val element: PsiElement) : StructureViewTreeElement {
    override fun getValue(): Any = element

    override fun getPresentation(): ItemPresentation = when (element) {
        is RenpyFile -> element.presentation ?: object : ItemPresentation {
            override fun getPresentableText() = element.name
            override fun getIcon(unused: Boolean) = element.getIcon(0)
        }
        is RenpyDeclaration -> element.presentation
        else -> error("unexpected $element")
    }

    override fun getChildren(): Array<StructureViewTreeElement> =
        directDeclarations(element).map { RenpyStructureElement(it) }.toTypedArray()

    private fun directDeclarations(root: PsiElement): List<RenpyDeclaration> {
        val result = mutableListOf<RenpyDeclaration>()
        fun walk(e: PsiElement) {
            var child = e.firstChild
            while (child != null) {
                if (child is RenpyDeclaration) {
                    if (child.kind != RenpyDeclKind.PYTHON || PsiTreeUtil.getParentOfType(child, RenpyDeclaration::class.java) == null) {
                        result += child
                    }
                } else {
                    walk(child)
                }
                child = child.nextSibling
            }
        }
        walk(root)
        return result
    }

    override fun navigate(requestFocus: Boolean) {
        (element as? NavigatablePsiElement)?.navigate(requestFocus)
    }

    override fun canNavigate(): Boolean = (element as? NavigatablePsiElement)?.canNavigate() == true
    override fun canNavigateToSource(): Boolean = canNavigate()
}
