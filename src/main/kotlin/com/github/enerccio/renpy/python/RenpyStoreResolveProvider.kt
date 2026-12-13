package com.github.enerccio.renpy.python

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.QualifiedName
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyQualifiedExpression
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.resolve.PyReferenceResolveProvider
import com.jetbrains.python.psi.resolve.fromFoothold
import com.jetbrains.python.psi.resolve.resolveQualifiedName
import com.jetbrains.python.psi.resolve.RatedResolveResult
import com.jetbrains.python.psi.types.TypeEvalContext

/**
 * Python in a `.rpy` file runs in Ren'Py's store, one namespace shared by every file. A name the
 * injected fragment does not define itself resolves to:
 *  1. a store name declared anywhere in the game or in the SDK's `renpy/common`: `define`,
 *     `default`, or a name bound in a `python` block of another file (as its Python element);
 *  2. a name of Ren'Py's default store (`renpy/defaultstore.py`): `Character`, `Dissolve`,
 *     `config` and everything `renpy.minstore` exports;
 *  3. `renpy` is Ren'Py's API, `renpy.exports`, as the store sees it at runtime
 *     (`globals()["renpy"] = renpy.exports`); the package's modules Ren'Py copies into it
 *     (`renpy.config`) come from [RenpyExportsMembersProvider].
 */
class RenpyStoreResolveProvider : PyReferenceResolveProvider {
    override fun resolveName(element: PyQualifiedExpression, context: TypeEvalContext): List<RatedResolveResult> {
        if (element.isQualified) return emptyList()
        val name = element.referencedName ?: return emptyList()
        val host = renpyHost(element) ?: return emptyList()
        screenLocal(host, name)?.let { return listOf(RatedResolveResult(RatedResolveResult.RATE_NORMAL, it)) }
        storeDeclarations(element, name).takeIf { it.isNotEmpty() }?.let { found ->
            return found.map { RatedResolveResult(RatedResolveResult.RATE_NORMAL, it) }
        }
        if (name == "renpy") renpyApi(element)?.let { return it }
        val builtins = defaultStore(element)?.multiResolveName(name).orEmpty()
            .mapNotNull { it.element?.let { e -> RatedResolveResult(RatedResolveResult.RATE_LOW, e) } }
        if (builtins.isNotEmpty()) return builtins
        namedStore(element, name)?.let { return listOf(RatedResolveResult(RatedResolveResult.RATE_LOW, it)) }
        return runtimeStoreNames(element, name).map { RatedResolveResult(RatedResolveResult.RATE_LOW, it) }
    }

    /**
     * `renpy` in the store: `renpy/exports/__init__.py` (Ren'Py 8.4+) or `renpy/exports.py`; null
     * without the SDK's sources.
     */
    private fun renpyApi(element: PsiElement): List<RatedResolveResult>? {
        val dir = defaultStore(element)?.containingDirectory ?: return null
        val exports = dir.findSubdirectory("exports")?.findFile("__init__.py") ?: dir.findFile("exports.py") ?: return null
        return listOf(RatedResolveResult(RatedResolveResult.RATE_NORMAL, exports))
    }

    /**
     * Names Ren'Py itself puts into the store while it starts or runs (`renpy.store._test = ...`,
     * `renpy.store._history_list = ...`): the targets of those assignments in the SDK's `renpy` package.
     */
    private fun runtimeStoreNames(element: PsiElement, name: String): List<PsiElement> {
        val store = defaultStore(element) ?: return emptyList()
        val renpyDir = store.containingDirectory ?: return emptyList()
        val assignments = CachedValuesManager.getCachedValue(renpyDir) {
            val found = HashMap<String, MutableList<Pair<com.intellij.openapi.vfs.VirtualFile, Int>>>()
            val pattern = Regex("""renpy\.store\.([A-Za-z_][A-Za-z_0-9]*)\s*=[^=]""")
            com.intellij.openapi.vfs.VfsUtilCore.iterateChildrenRecursively(renpyDir.virtualFile, null) { file ->
                if (!file.isDirectory && file.extension == "py") {
                    val text = runCatching { com.intellij.openapi.vfs.VfsUtilCore.loadText(file) }.getOrNull()
                    if (text != null) for (m in pattern.findAll(text)) {
                        found.getOrPut(m.groupValues[1]) { mutableListOf() }.add(file to m.range.first + "renpy.store.".length)
                    }
                }
                true
            }
            CachedValueProvider.Result.create(found as Map<String, List<Pair<com.intellij.openapi.vfs.VirtualFile, Int>>>, PsiModificationTracker.MODIFICATION_COUNT)
        }
        val psiManager = com.intellij.psi.PsiManager.getInstance(element.project)
        // The first assignment of each file is enough to navigate to.
        return assignments[name].orEmpty().distinctBy { it.first }.mapNotNull { (file, offset) ->
            psiManager.findFile(file)?.findElementAt(offset)
                ?.let { PsiTreeUtil.getParentOfType(it, com.jetbrains.python.psi.PyTargetExpression::class.java, false) }
        }
    }

    /**
     * Inside a screen, Python sees names that screen language binds: the variables of enclosing
     * `for` statements, then the screen's parameters and its `default` statements. Returns the
     * statement that binds [name].
     */
    private fun screenLocal(host: RenpyPythonCode, name: String): PsiElement? {
        var e: PsiElement? = host.parent
        while (e != null && e !is com.intellij.psi.PsiFile) {
            if (e is RenpyDeclaration && e.kind == RenpyDeclKind.SCREEN) {
                val header = e.text.substringBefore('\n')
                val params = Regex("""\((.*)\)""").find(header)?.groupValues?.get(1).orEmpty()
                if (params.split(',').any { it.trim().removePrefix("**").removePrefix("*").substringBefore('=').trim() == name }) return e
                val defaults = Regex("""(?m)^\s*default\s+([A-Za-z_][A-Za-z_0-9]*)\s*=""").findAll(e.text)
                if (defaults.any { it.groupValues[1] == name }) return e
                return null
            }
            if (e.node.elementType != RenpyElementTypes.BLOCK) {
                val header = e.text.substringBefore('\n')
                val targets = Regex("""^\s*for\s+(.+?)\s+in\s""").find(header)?.groupValues?.get(1)
                if (targets != null && targets.split(',', '(', ')').any { it.trim() == name }) return e
            }
            e = e.parent
        }
        return null
    }

    /** `gui`, `build`, ...: a store namespace that store names are declared in (`define gui.x`, `init python in build`). */
    private fun namedStore(element: PsiElement, name: String): PsiElement? {
        val project = element.project
        val namespaces = CachedValuesManager.getManager(project).getCachedValue(project) {
            val result = RenpyIndex.allKeys(RenpyIndexKeys.STORE, project).mapNotNullTo(HashSet()) { key ->
                key.substringBefore('.', "").takeIf { it.isNotEmpty() }
            }
            CachedValueProvider.Result.create(result, PsiModificationTracker.MODIFICATION_COUNT)
        }
        if (name !in namespaces) return null
        // The key list can hold keys whose files are gone: take the first with a declaration.
        return RenpyIndex.allKeys(RenpyIndexKeys.STORE, project).asSequence()
            .filter { it.startsWith("$name.") }
            .firstNotNullOfOrNull { RenpyIndex.find(RenpyIndexKeys.STORE, it, project).firstOrNull() }
    }

    companion object {
        /** The Ren'Py code an injected Python element belongs to, or null if it is not one. */
        /**
         * The Ren'Py code [element] is written in. A file's Python is one injected document over
         * many hosts, and `getInjectionHost` names only the first: map [element]'s own offset back.
         */
        fun renpyHost(element: PsiElement): RenpyPythonCode? {
            val ilm = InjectedLanguageManager.getInstance(element.project)
            val first = ilm.getInjectionHost(element) as? RenpyPythonCode ?: return null
            val offset = ilm.injectedToHost(element, element.textRange.startOffset)
            val leaf = first.containingFile.findElementAt(offset) ?: return first
            return PsiTreeUtil.getParentOfType(leaf, RenpyPythonCode::class.java, false) ?: first
        }

        private fun storeDeclarations(element: PsiElement, name: String): List<PsiElement> {
            val ownFile = element.containingFile
            return RenpyIndex.find(RenpyIndexKeys.STORE, name, element.project).mapNotNull { decl ->
                val python = pythonElement(decl)
                when {
                    python == null -> decl
                    // The fragment's own file is one Python module: Python resolves those names itself.
                    python.containingFile == ownFile -> null
                    else -> python
                }
            }
        }

        /**
         * The Python element a store declaration stands for: the function, class or assignment
         * target of a name bound in a python block, or the target of a `define`/`default`, whose
         * value is injected as that assignment.
         */
        fun pythonElement(decl: RenpyDeclaration): PsiElement? {
            if (decl.kind == RenpyDeclKind.DEFINE || decl.kind == RenpyDeclKind.DEFAULT) {
                val value = PsiTreeUtil.getChildOfType(decl, RenpyPythonCode::class.java) ?: return null
                val leaf = InjectedLanguageManager.getInstance(decl.project)
                    .findInjectedElementAt(decl.containingFile, value.textRange.startOffset) ?: return null
                val assignment = PsiTreeUtil.getParentOfType(leaf, com.jetbrains.python.psi.PyAssignmentStatement::class.java, com.jetbrains.python.psi.PyAugAssignmentStatement::class.java)
                return when (assignment) {
                    is com.jetbrains.python.psi.PyAssignmentStatement -> assignment.targets.firstOrNull()
                    is com.jetbrains.python.psi.PyAugAssignmentStatement -> assignment.target
                    else -> null
                }
            }
            if (decl.kind != RenpyDeclKind.PYTHON) return null
            val id = decl.nameIdentifier ?: return null
            val leaf = InjectedLanguageManager.getInstance(decl.project)
                .findInjectedElementAt(decl.containingFile, id.textRange.startOffset) ?: return null
            return PsiTreeUtil.getParentOfType(leaf, PyTargetExpression::class.java, PyFunction::class.java, PyClass::class.java)
        }

        /** `renpy/defaultstore.py` of the project's interpreter (the Ren'Py SDK's). */
        fun defaultStore(foothold: PsiElement): PyFile? {
            return resolveQualifiedName(QualifiedName.fromDottedString("renpy.defaultstore"), fromFoothold(foothold))
                .filterIsInstance<PyFile>().firstOrNull()
        }
    }
}
