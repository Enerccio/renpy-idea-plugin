package com.github.enerccio.renpy.lang

import com.intellij.lang.Language

object RenpyLanguage : Language("RenPy") {
    private fun readResolve(): Any = RenpyLanguage
    override fun getDisplayName(): String = "Ren'Py"
}
