package com.github.enerccio.renpy

import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.resolve.RenpyNameString
import com.github.enerccio.renpy.resolve.RenpyUndefinedNameStringInspection
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyNameStringTest : BasePlatformTestCase() {
    private val labels = "label start:\n    return\nlabel chapter2:\n    return\n"

    /** The reference at the first occurrence of [marker] in the open file, Ren'Py or injected Python. */
    private fun resolveAt(marker: String): PsiElement? {
        val offset = myFixture.file.text.indexOf(marker)
        assertTrue(marker, offset >= 0)
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(myFixture.file, offset)
        val ref = (injected?.let { generateSequence(it) { e -> e.parent }.firstNotNullOfOrNull { e -> e.references.firstOrNull() } })
            ?: myFixture.file.findReferenceAt(offset)
        return ref?.resolve()
    }

    fun testScreenActionsResolve() {
        myFixture.addFileToProject("labels.rpy", labels)
        myFixture.configureByText(
            "screens.rpy",
            "screen nav():\n    textbutton \"Go\" action Jump(\"chapter2\")\n    textbutton \"Again\" action [Call('start'), Hide(\"nav\")]\n",
        )
        assertEquals("chapter2", (resolveAt("chapter2\")") as RenpyDeclaration).name)
        assertEquals("start", (resolveAt("start'") as RenpyDeclaration).name)
        // Hide("nav") names a screen.
        val strings = PsiTreeUtil.findChildrenOfType(myFixture.file, RenpyNameString::class.java).map { "${it.kind}:${it.nameText}" }
        assertEquals(listOf("LABEL:chapter2", "LABEL:start", "SCREEN:nav"), strings)
    }

    fun testPythonCallsResolve() {
        myFixture.addFileToProject("labels.rpy", labels)
        myFixture.configureByText(
            "script.rpy",
            "label go:\n    \$ renpy.jump(\"chapter2\")\n    python:\n        if renpy.has_label('start'):\n            renpy.call(\"start\")\n",
        )
        assertEquals("chapter2", (resolveAt("chapter2") as RenpyDeclaration).name)
        assertEquals("start", (resolveAt("start')") as RenpyDeclaration).name)
        assertEquals("start", (resolveAt("start\")") as RenpyDeclaration).name)
    }

    fun testRenameReachesStrings() {
        myFixture.addFileToProject("screens.rpy", "screen nav():\n    textbutton \"Go\" action Jump(\"chapter2\")\n")
        myFixture.configureByText("script.rpy", "label chapter2:\n    return\nlabel start:\n    \$ renpy.jump('chapter2')\n    jump chapter2\n")
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("chapter2"))
        myFixture.renameElementAtCaret("finale")
        assertEquals("label finale:\n    return\nlabel start:\n    \$ renpy.jump('finale')\n    jump finale\n", myFixture.editor.document.text)
        assertEquals("screen nav():\n    textbutton \"Go\" action Jump(\"finale\")\n", myFixture.findFileInTempDir("screens.rpy").let { com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(it)!!.text })
    }

    fun testFindUsagesIncludesStrings() {
        myFixture.addFileToProject("screens.rpy", "screen nav():\n    textbutton \"Go\" action Jump(\"chapter2\")\n")
        myFixture.configureByText("script.rpy", "label chapter2:\n    return\nlabel start:\n    \$ renpy.call(\"chapter2\")\n    jump chapter2\n")
        val label = PsiTreeUtil.findChildrenOfType(myFixture.file, RenpyDeclaration::class.java).first { it.name == "chapter2" }
        val usages = myFixture.findUsages(label)
        assertEquals(3, usages.size)
    }

    fun testCompletionInJump() {
        myFixture.addFileToProject("labels.rpy", labels)
        myFixture.configureByText("screens.rpy", "screen nav():\n    textbutton \"Go\" action Jump(\"cha<caret>\")\n")
        myFixture.completeBasic()
        assertTrue(myFixture.editor.document.text, myFixture.editor.document.text.contains("Jump(\"chapter2\")"))
    }

    fun testUndefinedLabelsAreReported() {
        myFixture.enableInspections(RenpyUndefinedNameStringInspection())
        myFixture.addFileToProject("labels.rpy", labels)
        myFixture.configureByText(
            "screens.rpy",
            "screen nav():\n    textbutton \"Go\" action Jump(\"<warning descr=\"Label 'nowhere' is not defined\">nowhere</warning>\")\n" +
                "    textbutton \"Ok\" action Jump(\"start\")\n",
        )
        myFixture.checkHighlighting(true, false, false)
    }

    fun testGamePythonModules() {
        myFixture.addFileToProject("game/labels.rpy", labels)
        val module = myFixture.addFileToProject("game/flow.py", "import renpy\ndef finish():\n    renpy.jump(\"chapter2\")\n")
        myFixture.configureFromExistingVirtualFile(module.virtualFile)
        assertEquals("chapter2", (resolveAt("chapter2") as RenpyDeclaration).name)
        // Outside a game, a .py file's strings are left alone.
        val other = myFixture.addFileToProject("tools/build.py", "renpy.jump(\"chapter2\")\n")
        myFixture.configureFromExistingVirtualFile(other.virtualFile)
        assertNull(myFixture.file.findReferenceAt(myFixture.file.text.indexOf("chapter2")))
    }

    private val screens = "screen inventory():\n    text \"Bag\"\nscreen map_view(place):\n    text place\n"

    fun testScreenStringsResolve() {
        myFixture.addFileToProject("screens.rpy", screens)
        myFixture.configureByText(
            "ui.rpy",
            "screen hud():\n    textbutton \"Bag\" action [Show(\"inventory\"), ToggleScreen('map_view', place=\"x\")]\n" +
                "    textbutton \"Close\" action Hide(\"inventory\")\n" +
                "label go:\n    \$ renpy.show_screen(\"map_view\", \"town\")\n    \$ result = renpy.call_screen(\"inventory\")\n",
        )
        for (marker in listOf("inventory\"), To", "map_view', place", "inventory\")\nlabel", "map_view\", \"town", "inventory\")\n")) {
            val target = resolveAt(marker) as? RenpyDeclaration
            assertNotNull(marker, target)
            assertEquals(marker, com.github.enerccio.renpy.psi.RenpyDeclKind.SCREEN, target!!.kind)
        }
        assertEquals("map_view", (resolveAt("map_view\", \"town") as RenpyDeclaration).name)
    }

    fun testScreenRenameAndUsagesReachStrings() {
        myFixture.addFileToProject("ui.rpy", "screen hud():\n    textbutton \"Bag\" action Show(\"inventory\")\n")
        myFixture.configureByText("screens.rpy", "screen inventory():\n    text \"Bag\"\nlabel a:\n    call screen inventory\n    \$ renpy.hide_screen('inventory')\n")
        val screen = PsiTreeUtil.findChildrenOfType(myFixture.file, RenpyDeclaration::class.java).first { it.name == "inventory" }
        assertEquals(3, myFixture.findUsages(screen).size)
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("inventory"))
        myFixture.renameElementAtCaret("backpack")
        assertEquals("screen backpack():\n    text \"Bag\"\nlabel a:\n    call screen backpack\n    \$ renpy.hide_screen('backpack')\n", myFixture.editor.document.text)
        assertEquals(
            "screen hud():\n    textbutton \"Bag\" action Show(\"backpack\")\n",
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(myFixture.findFileInTempDir("ui.rpy"))!!.text,
        )
    }

    fun testScreenCompletion() {
        myFixture.addFileToProject("screens.rpy", screens)
        myFixture.configureByText("ui.rpy", "screen hud():\n    textbutton \"Bag\" action Show(\"inv<caret>\")\n")
        myFixture.completeBasic()
        assertTrue(myFixture.editor.document.text, myFixture.editor.document.text.contains("Show(\"inventory\")"))
    }

    fun testUndefinedScreensAreReportedWhereTheyMustExist() {
        myFixture.enableInspections(RenpyUndefinedNameStringInspection())
        myFixture.addFileToProject("screens.rpy", screens)
        myFixture.configureByText(
            "ui.rpy",
            "screen hud():\n    textbutton \"A\" action Show(\"<warning descr=\"Screen 'nowhere' is not defined\">nowhere</warning>\")\n" +
                "    textbutton \"B\" action Show(\"inventory\")\n" +
                // A tag, or a game menu label `stats_screen`: not reported.
                "    textbutton \"C\" action [Hide(\"some_tag\"), ShowMenu(\"stats\")]\n",
        )
        myFixture.checkHighlighting(true, false, false)
    }
}
