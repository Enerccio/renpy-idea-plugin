package com.github.enerccio.renpy.python

import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.PythonLanguage

/**
 * Injects Python into every `python:` block and `$` line of a Ren'Py file, as one Python
 * document per file: the fragments run in one namespace (the store), so a name assigned in one
 * block is visible in the next. Each block's own indentation is removed, so every fragment sits
 * at the top level of the injected module.
 */
class RenpyPythonInjector : MultiHostInjector {
    override fun elementsToInjectIn(): List<Class<out PsiElement>> = listOf(RenpyPythonCode::class.java)

    override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
        val host = context as? RenpyPythonCode ?: return
        // The whole file is one injection. The platform asks per host and reuses the result for
        // every host a registration covers, so register all of them whichever host asks.
        val hosts = PsiTreeUtil.findChildrenOfType(host.containingFile, RenpyPythonCode::class.java)

        registrar.startInjecting(PythonLanguage.getInstance())
        for (h in hosts) {
            val ranges = h.pythonLineRanges().filter { !it.isEmpty || it.startOffset == 0 }
            for ((i, range) in ranges.withIndex()) {
                val last = i == ranges.size - 1
                // The host does not include the line break after its last line.
                val suffix = if (last && !h.text.endsWith("\n")) "\n" else null
                // A define/default value becomes the assignment it stands for: `e = Character(...)`.
                val prefix = if (i == 0) h.valuePrefix else null
                registrar.addPlace(prefix, suffix, h, range)
            }
        }
        registrar.doneInjecting()
    }
}
