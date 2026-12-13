package com.github.enerccio.renpy.psi

import com.github.enerccio.renpy.lang.RenpyFile
import com.github.enerccio.renpy.lang.RenpyLanguage
import com.intellij.psi.stubs.PsiFileStub
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IStubFileElementType

class RenpyElementType(debugName: String) : IElementType(debugName, RenpyLanguage) {
    override fun toString(): String = "Renpy:" + super.toString()
}

/** What a reference element points at. */
enum class RenpyRefKind { LABEL, SCREEN, IMAGE, CHARACTER, TRANSFORM, TRANSITION, STYLE }

class RenpyReferenceElementType(debugName: String, val kind: RenpyRefKind) : IElementType(debugName, RenpyLanguage) {
    override fun toString(): String = "Renpy:" + super.toString()
}

/** Composite (non-stub) element types produced by [com.github.enerccio.renpy.lang.RenpyParser]. */
object RenpyElementTypes {
    // Statements
    @JvmField val JUMP = RenpyElementType("JUMP_STATEMENT")
    @JvmField val CALL = RenpyElementType("CALL_STATEMENT")
    @JvmField val RETURN = RenpyElementType("RETURN_STATEMENT")
    @JvmField val MENU = RenpyElementType("MENU_STATEMENT")
    @JvmField val MENU_CHOICE = RenpyElementType("MENU_CHOICE")
    @JvmField val SAY = RenpyElementType("SAY_STATEMENT")
    @JvmField val SHOW = RenpyElementType("SHOW_STATEMENT")
    @JvmField val SCENE = RenpyElementType("SCENE_STATEMENT")
    @JvmField val HIDE = RenpyElementType("HIDE_STATEMENT")
    @JvmField val WITH = RenpyElementType("WITH_STATEMENT")
    @JvmField val INIT = RenpyElementType("INIT_STATEMENT")
    @JvmField val PYTHON = RenpyElementType("PYTHON_STATEMENT")
    @JvmField val PYTHON_LINE = RenpyElementType("PYTHON_LINE")
    @JvmField val TRANSLATE = RenpyElementType("TRANSLATE_STATEMENT")
    @JvmField val IF = RenpyElementType("IF_STATEMENT")
    @JvmField val WHILE = RenpyElementType("WHILE_STATEMENT")
    @JvmField val USE = RenpyElementType("USE_STATEMENT")
    @JvmField val GENERIC = RenpyElementType("STATEMENT")

    // Structure
    @JvmField val BLOCK = RenpyElementType("BLOCK")
    @JvmField val PYTHON_CODE = RenpyElementType("PYTHON_CODE")
    @JvmField val NAME = RenpyElementType("NAME")
    /** The string of `Jump("x")`, `Call("x")`, ... in Ren'Py code (screen actions): a label's name. */
    @JvmField val LABEL_STRING = RenpyElementType("LABEL_STRING")

    /** The string of `Show("x")`, `ToggleScreen("x")`, ... in Ren'Py code: a screen's name. */
    @JvmField val SCREEN_STRING = RenpyElementType("SCREEN_STRING")

    /** The string of `renpy.show("x")`, `renpy.hide("x")`, ... in Ren'Py code: an image's name. */
    @JvmField val IMAGE_STRING = RenpyElementType("IMAGE_STRING")

    // References
    @JvmField val LABEL_REF = RenpyReferenceElementType("LABEL_REF", RenpyRefKind.LABEL)
    @JvmField val SCREEN_REF = RenpyReferenceElementType("SCREEN_REF", RenpyRefKind.SCREEN)
    @JvmField val IMAGE_REF = RenpyReferenceElementType("IMAGE_REF", RenpyRefKind.IMAGE)
    @JvmField val CHARACTER_REF = RenpyReferenceElementType("CHARACTER_REF", RenpyRefKind.CHARACTER)
    @JvmField val TRANSFORM_REF = RenpyReferenceElementType("TRANSFORM_REF", RenpyRefKind.TRANSFORM)
    @JvmField val TRANSITION_REF = RenpyReferenceElementType("TRANSITION_REF", RenpyRefKind.TRANSITION)
    @JvmField val STYLE_REF = RenpyReferenceElementType("STYLE_REF", RenpyRefKind.STYLE)
}

object RenpyFileStubType : IStubFileElementType<PsiFileStub<RenpyFile>>("RENPY_FILE", RenpyLanguage) {
    override fun getStubVersion(): Int = 9
    override fun getExternalId(): String = "renpy.FILE"
}
