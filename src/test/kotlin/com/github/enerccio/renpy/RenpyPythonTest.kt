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
}
