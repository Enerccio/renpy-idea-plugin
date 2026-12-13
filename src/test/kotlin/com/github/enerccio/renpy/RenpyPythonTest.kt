package com.github.enerccio.renpy

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.python.PythonLanguage
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyReferenceExpression
import com.jetbrains.python.psi.PyTargetExpression

class RenpyPythonTest : BasePlatformTestCase() {
    private fun injectedAt(marker: String): PsiFile {
        val offset = myFixture.file.text.indexOf(marker)
        assertTrue("marker $marker", offset >= 0)
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(myFixture.file, offset)
        assertNotNull("no injection at $marker", injected)
        val file = injected!!.containingFile
        assertEquals(PythonLanguage.getInstance(), file.language)
        return file
    }

    fun testBlockAndLineFormOneModule() {
        myFixture.configureByText(
            "a.rpy",
            """
            init python:
                def helper(n):
                    return n * 2
                counter = 1

            label start:
                ${'$'} counter = helper(counter)
                python:
                    if counter:
                        counter += 1
                return
            """.trimIndent() + "\n",
        )
        val py = injectedAt("helper(counter)")
        // The injected module is valid Python: the block indentation was removed.
        assertEquals(emptyList<String>(), com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(py, com.intellij.psi.PsiErrorElement::class.java).map { it.errorDescription })
        assertEquals("def helper(n):\n    return n * 2\ncounter = 1\ncounter = helper(counter)\nif counter:\n    counter += 1\n", py.text)
        // `helper` in the `$` line resolves to the function from the init block.
        val ref = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(py, PyReferenceExpression::class.java).first { it.name == "helper" }
        assertTrue(ref.reference.resolve() is PyFunction)
        assertSame(py, injectedAt("counter += 1"))
        assertTrue(com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(py, PyTargetExpression::class.java).any { it.name == "counter" })
    }

    fun testEditingInjectedCodeKeepsIndentation() {
        // With the caret inside a block, the fixture opens the injected Python file itself.
        myFixture.configureByText("a.rpy", "init python:\n    x = 1\n    y = <caret>2\n")
        val pdm = com.intellij.psi.PsiDocumentManager.getInstance(project)
        val injectedFile = myFixture.file
        assertEquals(PythonLanguage.getInstance(), injectedFile.language)
        val doc = pdm.getDocument(injectedFile)!!
        assertEquals("x = 1\ny = 2\n", doc.text)
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            doc.insertString(doc.text.indexOf("2"), "41 + ")
        }
        pdm.commitAllDocuments()
        val hostFile = InjectedLanguageManager.getInstance(project).getTopLevelFile(injectedFile)
        // Edits in the injected document go back into the block with its indentation.
        assertEquals("init python:\n    x = 1\n    y = 41 + 2\n", pdm.getDocument(hostFile)!!.text)
    }

    private fun resolveIn(file: PsiFile, name: String): com.intellij.psi.PsiElement? {
        val offset = file.text.indexOf(name)
        val leaf = InjectedLanguageManager.getInstance(project).findInjectedElementAt(file, offset)!!
        val ref = com.intellij.psi.util.PsiTreeUtil.getParentOfType(leaf, PyReferenceExpression::class.java)!!
        return ref.reference.resolve()
    }

    fun testStoreNamesResolveAcrossFiles() {
        myFixture.addFileToProject("renpy/__init__.py", "")
        myFixture.addFileToProject("renpy/minstore.py", "class Character(object):\n    pass\n")
        myFixture.addFileToProject("renpy/defaultstore.py", "from renpy.minstore import *\nimport renpy\n")
        myFixture.addFileToProject("game/vars.rpy", "default score = 0\ninit python:\n    def bonus():\n        return 1\n")
        val file = myFixture.addFileToProject(
            "game/script.rpy",
            "label start:\n    \$ score += bonus()\n    \$ hero = Character(\"Hero\")\n    \$ nowhere()\n",
        )
        // A default's value is injected as `score = 0`: the name resolves to that Python target.
        val score = resolveIn(file, "score")
        assertTrue("$score", score is PyTargetExpression && score.name == "score")
        assertEquals("vars.rpy", InjectedLanguageManager.getInstance(project).getTopLevelFile(score!!).name)
        val bonus = resolveIn(file, "bonus")
        assertTrue("$bonus", bonus is PyFunction)
        assertEquals("vars.rpy", InjectedLanguageManager.getInstance(project).getTopLevelFile(bonus!!).name)
        val character = resolveIn(file, "Character")
        assertTrue("$character", character is com.jetbrains.python.psi.PyClass)
        assertNull(resolveIn(file, "nowhere"))
    }

    fun testDefineValueIsPythonWithItsType() {
        myFixture.addFileToProject("renpy/__init__.py", "")
        myFixture.addFileToProject("renpy/minstore.py", "class Character(object):\n    def __init__(self, name, **kw):\n        self.name = name\n    def predict(self, what):\n        pass\n")
        myFixture.addFileToProject("renpy/defaultstore.py", "from renpy.minstore import *\n")
        myFixture.addFileToProject("game/characters.rpy", "define e = Character(\"Eileen\", color=\"#c8ffc8\")\n")
        myFixture.configureByText("script.rpy", "label start:\n    \$ e.<caret>\n")
        myFixture.completeBasic()
        val items = myFixture.lookupElementStrings.orEmpty()
        assertTrue(items.toString(), "predict" in items && "name" in items)
    }

    fun testDefineValueIsInjected() {
        myFixture.configureByText("a.rpy", "define config.name = _(\"My game\")\ndefine -2 gui.size += 1\n")
        val py = injectedAt("_(")
        assertEquals("config.name = _(\"My game\")\ngui.size += 1\n", py.text)
    }

    fun testScreenLanguageNamesAndNamedStores() {
        myFixture.addFileToProject("game/gui.rpy", "define gui.slot_cols = 3\ninit python in build:\n    name = \"x\"\n")
        val file = myFixture.addFileToProject(
            "game/screens.rpy",
            "screen slots(title, page=1):\n    default chosen = None\n    for i in range(gui.slot_cols):\n" +
                "        \$ slot = i + page\n        \$ build.name = title\n    \$ picked = chosen\n    \$ cols = gui.slot_cols\n",
        )
        assertTrue(resolveIn(file, "i + page")?.text.orEmpty().startsWith("for i in"))
        assertTrue(resolveIn(file, "page\n")?.text.orEmpty().startsWith("screen slots"))
        assertTrue(resolveIn(file, "title\n")?.text.orEmpty().startsWith("screen slots"))
        assertTrue(resolveIn(file, "chosen\n")?.text.orEmpty().startsWith("screen slots"))
        val gui = resolveIn(file, "gui.slot_cols\n")
        val build = resolveIn(file, "build.name")
        assertTrue("gui=$gui build=$build", gui != null && build != null)
    }

    fun testNamesRenpyPutsIntoTheStore() {
        myFixture.addFileToProject("renpy/__init__.py", "")
        myFixture.addFileToProject("renpy/defaultstore.py", "")
        myFixture.addFileToProject("renpy/main.py", "import renpy\ndef run():\n    renpy.store._test = object()\n")
        val file = myFixture.addFileToProject("game/t.rpy", "label start:\n    \$ _test.timeout = 2.0\n")
        val target = resolveIn(file, "_test")
        assertTrue("$target", target is PyTargetExpression && target.containingFile.name == "main.py")
    }

    /**
     * In the store `renpy` is Ren'Py's API, `renpy.exports` (defaultstore.py ends with
     * `globals()["renpy"] = renpy.exports`), and Ren'Py copies the package's modules into it:
     * `renpy.block_rollback` is the function, `renpy.config` the module.
     */
    fun testRenpyIsTheApi() {
        myFixture.addFileToProject("renpy/__init__.py", "from . import config as config\nfrom . import rollback as rollback\n")
        myFixture.addFileToProject("renpy/config.py", "developer = False\n")
        myFixture.addFileToProject("renpy/rollback.py", "class Rollback(object):\n    pass\n")
        myFixture.addFileToProject("renpy/exports/__init__.py",
            "import renpy as renpy\nfrom renpy.exports.rollbackexports import (\n    block_rollback as block_rollback,\n    rollback as rollback,\n)\n")
        myFixture.addFileToProject("renpy/exports/rollbackexports.py", "def block_rollback(purge=False):\n    pass\ndef rollback(force=False):\n    pass\n")
        myFixture.addFileToProject("renpy/defaultstore.py", "import renpy\nglobals()[\"renpy\"] = renpy.exports\n")
        val file = myFixture.addFileToProject("game/t.rpy",
            "label start:\n    \$ renpy.block_rollback()\n    \$ renpy.rollback()\n    \$ d = renpy.config.developer\n    return\n")
        val block = resolveIn(file, "block_rollback")
        assertTrue("$block", block is PyFunction && block.containingFile.name == "rollbackexports.py")
        val rollback = resolveIn(file, ".rollback()")
        assertTrue("$rollback", rollback is PyFunction && rollback.name == "rollback")
        val config = resolveIn(file, "config")
        assertTrue("$config", config is PsiFile && config.name == "config.py")
        myFixture.enableInspections(
            com.jetbrains.python.inspections.unresolvedReference.PyUnresolvedReferencesInspection::class.java,
            com.jetbrains.python.inspections.PyCallingNonCallableInspection::class.java,
        )
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        val problems = myFixture.doHighlighting().filter { it.severity >= com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING }.map { it.description }
        assertEquals(emptyList<String>(), problems)
    }

    /** Before Ren'Py 8.4 `renpy.exports` was one module, `renpy/exports.py`. */
    fun testRenpyIsTheApiInOlderSdks() {
        myFixture.addFileToProject("renpy/__init__.py", "")
        myFixture.addFileToProject("renpy/exports.py", "def pause(delay=None):\n    pass\n")
        myFixture.addFileToProject("renpy/defaultstore.py", "import renpy\n")
        val file = myFixture.addFileToProject("game/t.rpy", "label start:\n    \$ renpy.pause(1.0)\n    return\n")
        val pause = resolveIn(file, "pause")
        assertTrue("$pause", pause is PyFunction && pause.containingFile.name == "exports.py")
    }

    /** `$ game = Game()` in a label sets a store variable: other files' Python sees it. In a screen it is the screen's. */
    fun testDollarAssignmentsAreStoreNames() {
        myFixture.addFileToProject("game/a.rpy",
            "init python:\n    class Game(object):\n        def __init__(self):\n            self.runner = None\n\nlabel start:\n    \$ game = Game()\n    return\n\nscreen s():\n    \$ local_only = 1\n    text \"x\"\n")
        val file = myFixture.addFileToProject("game/b.rpy", "init python:\n    def crunner():\n        return game.runner\n    v = local_only\n")
        val game = resolveIn(file, "game")
        assertTrue("$game", game is PyTargetExpression && com.intellij.lang.injection.InjectedLanguageManager.getInstance(project).getTopLevelFile(game).name == "a.rpy")
        val runner = resolveIn(file, ".runner")
        assertTrue("$runner", runner is PyTargetExpression && runner.name == "runner")
        assertNull(resolveIn(file, "local_only"))
    }

    /** A store variable from another file keeps its type for highlighting too, not only completion. */
    fun testDefineMemberResolvesAcrossFiles() {
        myFixture.addFileToProject("renpy/__init__.py", "")
        myFixture.addFileToProject("renpy/minstore.py", "class Character(object):\n    def __init__(self, name, **kw):\n        self.name = name\n    def predict(self, what):\n        pass\n")
        myFixture.addFileToProject("renpy/defaultstore.py", "from renpy.minstore import *\n")
        myFixture.addFileToProject("game/characters.rpy", "define e = Character(\"Eileen\", color=\"#c8ffc8\")\n")
        val file = myFixture.addFileToProject("game/script.rpy", "label start:\n    \$ e.predict(1)\n")
        assertNotNull(resolveIn(file, ".predict"))
    }
}
