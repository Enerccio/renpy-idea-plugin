package com.github.enerccio.renpy

import com.github.enerccio.renpy.editor.RenpyFoldingBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyEditorTest : BasePlatformTestCase() {
    fun testEnterIndentsAfterColon() {
        myFixture.configureByText("a.rpy", "label start:<caret>\n")
        myFixture.type("\n")
        myFixture.type("e \"hi\"\n")
        assertEquals("label start:\n    e \"hi\"\n    \n", myFixture.editor.document.text)
    }

    fun testEnterIgnoresColonInComment() {
        myFixture.configureByText("a.rpy", "label start:\n    \"a\" # note:<caret>\n")
        myFixture.type("\n")
        assertEquals("label start:\n    \"a\" # note:\n    \n", myFixture.editor.document.text)
    }

    fun testBackspaceGoesBackOneBlockLevel() {
        myFixture.configureByText("a.rpy", "label start:\n    menu:\n        \"A\":\n            jump a\n            <caret>\n")
        myFixture.type("\b")
        assertEquals("label start:\n    menu:\n        \"A\":\n            jump a\n        \n", myFixture.editor.document.text)
        myFixture.type("\b")
        assertEquals("label start:\n    menu:\n        \"A\":\n            jump a\n    \n", myFixture.editor.document.text)
        myFixture.type("\b")
        assertEquals("label start:\n    menu:\n        \"A\":\n            jump a\n\n", myFixture.editor.document.text)
    }

    fun testBackspaceAfterTextDeletesOneCharacter() {
        // After text Backspace is ordinary; in indentation off a level it goes to the enclosing block's.
        myFixture.configureByText("a.rpy", "label start:\n    e \"hi\"  <caret>\n")
        myFixture.type("\b")
        assertEquals("label start:\n    e \"hi\" \n", myFixture.editor.document.text)
        myFixture.configureByText("b.rpy", "label start:\n      <caret>\n")
        myFixture.type("\b")
        assertEquals("label start:\n\n", myFixture.editor.document.text)
    }

    fun testFoldsBlocks() {
        myFixture.configureByText("a.rpy", "label start:\n    menu:\n        \"A\":\n            return\n\nlabel b:\n    return\n")
        val folds = RenpyFoldingBuilder().buildFoldRegions(myFixture.file, myFixture.editor.document, false)
            .map { myFixture.editor.document.getText(it.range) }
        assertEquals(
            listOf(
                "\n    menu:\n        \"A\":\n            return",
                "\n        \"A\":\n            return",
                "\n            return",
                "\n    return",
            ),
            folds,
        )
    }

    fun testStructureView() {
        myFixture.configureByText(
            "a.rpy",
            "define e = Character(\"E\")\nlabel start:\n    label .inner:\n        return\nscreen hud():\n    text \"x\"\ninit python:\n    x = 1\n    def f():\n        y = 2\n",
        )
        myFixture.testStructureView { component ->
            PlatformTestUtil.expandAll(component.tree)
            fun dump(e: TreeElement, depth: Int): String =
                "  ".repeat(depth) + e.presentation.presentableText + "\n" + e.children.joinToString("") { dump(it, depth + 1) }
            assertEquals(
                "a.rpy\n  e\n  start\n    start.inner\n  hud\n  x\n  f\n",
                dump(component.treeModel.root, 0),
            )
        }
    }

    fun testAnnotatorColorsNames() {
        myFixture.configureByText("a.rpy", "define e = Character(\"E\")\nlabel start:\n    e \"hi\"\n    jump start\n")
        // Only the plugin's own colours: the define's value is Python and highlighted as such.
        val infos = myFixture.doHighlighting().filter { it.forcedTextAttributesKey?.externalName?.startsWith("RENPY_") == true }
            .map { "${myFixture.editor.document.getText(com.intellij.openapi.util.TextRange(it.startOffset, it.endOffset))}=${it.forcedTextAttributesKey.externalName}" }
        assertEquals(
            listOf("e=RENPY_CHARACTER", "start=RENPY_LABEL_DECLARATION", "e=RENPY_CHARACTER", "start=RENPY_LABEL_REFERENCE"),
            infos,
        )
    }
}
