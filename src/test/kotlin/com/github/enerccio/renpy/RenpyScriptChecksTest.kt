package com.github.enerccio.renpy

import com.github.enerccio.renpy.inspection.RenpyDefineChangedInspection
import com.github.enerccio.renpy.inspection.RenpyTextTagInspection
import com.github.enerccio.renpy.inspection.RenpyTextTags
import com.github.enerccio.renpy.inspection.RenpyUnreachableStatementInspection
import com.intellij.codeInspection.InspectionManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyScriptChecksTest : BasePlatformTestCase() {
    private fun unreachableLines(text: String): List<Int> {
        val file = myFixture.configureByText("flow.rpy", text)
        val doc = myFixture.editor.document
        return RenpyUnreachableStatementInspection().checkFile(file, InspectionManager.getInstance(project), false).orEmpty()
            .map { doc.getLineNumber(it.psiElement.textRange.startOffset) + 1 }
    }

    fun testUnreachableAfterJumpUntilNextLabel() {
        assertEquals(
            listOf(3, 6),
            unreachableLines(
                "label a:\n    jump b\n    \"lost\"\n    define x = 1\n    return\n    \$ y = 2\nlabel b:\n    \"ok\"\n",
            ),
        )
    }

    fun testMenusAlwaysContinueIfsOnlyWithoutElse() {
        val text = """
            label a:
                menu:
                    "One":
                        jump a
                "after menu"
                if x:
                    jump a
                "after if"
                if x:
                    jump a
                else:
                    return
                "after if else"
                while True:
                    "loop"
                "after while"
        """.trimIndent() + "\n"
        // After an if/else that leaves in every branch, everything up to the next label is lost.
        assertEquals(listOf(13, 14, 16), unreachableLines(text))
    }

    fun testCallFromAndNamedMenuAreLabels() {
        val text = "label a:\n    jump a\n    call a from a_back\n    \"back\"\n    jump a\n    menu m:\n        \"X\":\n            pass\n    \"after\"\n"
        assertEquals(listOf(3), unreachableLines(text))
    }

    fun testUnreachableFixRemovesTheStatement() {
        myFixture.enableInspections(RenpyUnreachableStatementInspection())
        myFixture.configureByText("flow.rpy", "label a:\n    jump a\n    \"lo<caret>st\"\n")
        myFixture.launchAction(myFixture.findSingleIntention("Remove unreachable statement"))
        assertEquals("label a:\n    jump a\n", myFixture.editor.document.text)
    }

    fun testTextTags() {
        val known = mapOf("b" to true, "i" to true, "w" to false, "" to true)
        assertNull(RenpyTextTags.check("{b}x{/b}{w=1}", known))
        assertEquals("Close text tag '{/i}' does not match open text tag '{b}'.", RenpyTextTags.check("{b}x{/i}", known))
        assertEquals("Text tag 'wiggle' is not known.", RenpyTextTags.check("{wiggle}x", known))
        assertNull(RenpyTextTags.check("{wiggle}x", null))
        assertEquals("Open text tag at end of string \"it's {b\".", RenpyTextTags.check("it's {b", known))
        assertNull(RenpyTextTags.check("{b}x", known))
        assertEquals("One or more text tags were left open at the end of the string: 'b'", RenpyTextTags.check("{b}x", known, checkUnclosed = true))
    }

    fun testTextTagInspection() {
        myFixture.enableInspections(RenpyTextTagInspection())
        myFixture.configureByText(
            "tags.rpy",
            """
            define config.custom_text_tags["wave"] = None
            label a:
                e <warning descr="Close text tag '{/i}' does not match open text tag '{b}'.">"Bad {b}tags{/i}."</warning>
                "Custom {wave}tag{/wave} and {{literal}."
                menu:
                    <warning descr="Text tag 'wiggle' is not known.">"{wiggle}Choice"</warning>:
                        pass
                <weak_warning descr="One or more text tags were left open at the end of the string: 'b'; Ren'Py closes them there">"Open {b}bold."</weak_warning>
            """.trimIndent() + "\n",
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testDefineChangedAtRuntime() {
        myFixture.enableInspections(RenpyDefineChangedInspection())
        myFixture.addFileToProject("defs.rpy", "define flag = 1\ndefine e = Character(\"E\")\ndefault money = 0\n")
        myFixture.configureByText(
            "script.rpy",
            """
            init python:
                flag = 3
            label a:
                ${'$'} <warning descr="'flag' is declared with define, so this change is not saved or rolled back: declare it with default">flag</warning> = 2
                ${'$'} money = 5
                python:
                    <warning descr="'flag' is declared with define, so this change is not saved or rolled back: declare it with default">flag</warning> += 1
                    def f():
                        flag = 4
                python hide:
                    flag = 5
            screen s():
                ${'$'} flag = 6
            """.trimIndent() + "\n",
        )
        myFixture.checkHighlighting(true, false, false)
    }

    fun testDefineChangedFixMakesItADefault() {
        myFixture.enableInspections(RenpyDefineChangedInspection())
        val defs = myFixture.addFileToProject("defs.rpy", "define flag = 1\n")
        myFixture.configureByText("script.rpy", "label a:\n    \$ fl<caret>ag = 2\n")
        myFixture.launchAction(myFixture.findSingleIntention("Declare with default"))
        assertEquals("default flag = 1\n", defs.viewProvider.document!!.text)
    }

    fun testTabsAreErrorsAndCanBeReplaced() {
        myFixture.configureByText(
            "tabs.rpy",
            "label a:\n<error descr=\"Tab character is not allowed in Ren'Py scripts\">\t</error>\"Hi\t there\"\n" +
                "<error descr=\"Tab character is not allowed in Ren'Py scripts\">\t</error>if x:\n" +
                "<error descr=\"Tab character is not allowed in Ren'Py scripts\">\t\t</error>pass # a\ttab\n",
        )
        myFixture.checkHighlighting(false, false, false)
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf('\t'))
        myFixture.launchAction(myFixture.findSingleIntention("Replace tabs with spaces in this file"))
        assertEquals("label a:\n    \"Hi\t there\"\n    if x:\n        pass # a\ttab\n", myFixture.editor.document.text)
    }

    fun testIndentedFirstLineIsAnError() {
        myFixture.configureByText("indent.rpy", "  <error descr=\"Unexpected indentation at start of file\">l</error>abel a:\n      \"x\"\n")
        myFixture.checkHighlighting(false, false, false)
    }

    fun testStoreNamesSetAgainAreNotRedeclarations() {
        myFixture.enableInspections(com.jetbrains.python.inspections.PyRedeclarationInspection())
        myFixture.configureByText(
            "script.rpy",
            "default money = 0\nlabel a:\n    \$ money = 5\n    \"You have [money].\"\n    \$ money = 6\n" +
                "init python:\n    def outer():\n        def g():\n            pass\n        def <warning descr=\"Redeclared 'g' defined above without usage\">g</warning>():\n            pass\n        return g\n",
        )
        myFixture.checkHighlighting(true, false, false)
    }
}
