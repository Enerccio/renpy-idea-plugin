package com.github.enerccio.renpy.python

import com.jetbrains.python.codeInsight.PyCustomMember
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.types.PyModuleMembersProvider
import com.jetbrains.python.psi.types.TypeEvalContext

/**
 * At startup Ren'Py copies the `renpy` package's names into `renpy.exports` (`renpy/__init__.py`:
 * "Import everything into renpy.exports, provided it isn't already there"), so in the store
 * `renpy.config`, `renpy.store` and `renpy.display` work although `renpy` is `renpy.exports`.
 */
class RenpyExportsMembersProvider : PyModuleMembersProvider() {
    override fun getMembersByQName(module: PyFile, qName: String, context: TypeEvalContext): Collection<PyCustomMember> {
        if (qName != "renpy.exports") return emptyList()
        val dir = (if (module.name == "__init__.py") module.containingDirectory?.parentDirectory else module.containingDirectory) ?: return emptyList()
        val pkg = dir.findFile("__init__.py") as? PyFile ?: return emptyList()
        val members = ArrayList<PyCustomMember>()
        val seen = HashSet<String>()
        // The package's modules (`renpy.config`), then the names its __init__ binds.
        for (sub in dir.subdirectories) if (sub.findFile("__init__.py") != null && seen.add(sub.name)) members += PyCustomMember(sub.name, sub)
        for (f in dir.files) if (f.name.endsWith(".py") && f.name != "__init__.py") {
            val name = f.name.removeSuffix(".py")
            if (seen.add(name)) members += PyCustomMember(name, f)
        }
        return members
    }
}
