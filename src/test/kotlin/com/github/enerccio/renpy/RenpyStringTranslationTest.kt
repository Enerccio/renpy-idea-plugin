package com.github.enerccio.renpy

import com.github.enerccio.renpy.translation.PyStringLiteral
import com.github.enerccio.renpy.translation.RenpyStaleStringTranslationInspection
import com.github.enerccio.renpy.translation.RenpyStrings
import com.github.enerccio.renpy.translation.RenpyUntranslatedStringInspection
import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyStringTranslationTest : BasePlatformTestCase() {
    fun testPythonStringLiterals() {
        assertEquals("a  b", PyStringLiteral.eval("\"a  b\""))
        assertEquals("it's\n\"x\"\t\u00e9", PyStringLiteral.eval("'it\\'s\\n\"x\"\\t\\xe9'"))
        assertEquals("ab", PyStringLiteral.eval("\"a\" \n 'b'"))
        assertEquals("C:\\new", PyStringLiteral.eval("r\"C:\\new\""))
        assertEquals("one\ntwo", PyStringLiteral.eval("u\"\"\"one\ntwo\"\"\""))
        assertEquals("\u2028", PyStringLiteral.eval("\"\\u2028\""))
        assertNull(PyStringLiteral.eval("b\"x\""))
        assertNull(PyStringLiteral.eval("f\"{x}\""))
        assertNull(PyStringLiteral.eval("name"))
    }

    fun testScanFindsWhatRenpyTranslates() {
        val file = myFixture.configureByText(
            "script.rpy",
            """
            define gui.about = _p(${"\"\"\""}
                First line
                joined.

                New paragraph.
                ${"\"\"\""})
            # _("Not this one: a comment")
            screen s():
                textbutton _("Start") action Start()
                text "Plain text is not scanned"
            label a:
                e "Dialogue is not a string."
                menu:
                    "Which  way?"
                    "Left {b}now{/b}":
                        ${'$'} msg = __('Went left') + _( "joined " "parts" )
                    "Right" if x:
                        pass
            """.trimIndent() + "\n",
        )
        assertEquals(
            listOf("First line joined.\n\nNew paragraph.", "Start", "Which way?", "Left {b}now{/b}", "Went left", "joined parts", "Right"),
            RenpyStrings.scan(file).map { it.text },
        )
    }

    fun testTranslationsAreRead() {
        val text = "translate french strings:\n\n    # game/script.rpy:3\n    old \"Start\"\n    new \"Commencer\"\n\n" +
            "    old 'it\\'s'  # a comment\n    new \"c'est\"\n\ntranslate french start_123:\n    old \"no\"\n"
        assertEquals(listOf("french:Start", "french:it's"), RenpyStrings.translations(text).map { "${it.language}:${it.text}" })
    }

    private val french = "translate french strings:\n\n    # game/script.rpy:3\n    old \"Start\"\n    new \"Commencer\"\n\n" +
        "    # game/script.rpy:9\n    old \"Gone\"\n    new \"Parti\"\n\n    old \"Shown as plain text\"\n    new \"Texte\"\n"

    fun testUntranslatedStrings() {
        myFixture.enableInspections(RenpyUntranslatedStringInspection())
        myFixture.addFileToProject("game/tl/french/strings.rpy", french)
        myFixture.addFileToProject("game/tl/spanish/strings.rpy", "translate spanish strings:\n    old \"Start\"\n    new \"Empezar\"\n")
        val script = myFixture.addFileToProject(
            "game/screens.rpy",
            "screen s():\n    textbutton _(\"Start\") action Start()\n" +
                "    textbutton _(<weak_warning descr=\"Not translated into french, spanish\">\"Quit\"</weak_warning>) action Quit()\n",
        )
        myFixture.configureFromExistingVirtualFile(script.virtualFile)
        myFixture.checkHighlighting(false, false, true)
    }

    fun testStaleTranslationsAndTheirRemoval() {
        myFixture.enableInspections(RenpyStaleStringTranslationInspection())
        myFixture.addFileToProject("game/screens.rpy", "screen s():\n    textbutton _(\"Start\") action Start()\n    text \"Shown as plain text\"\n")
        val tl = myFixture.addFileToProject("game/tl/french/strings.rpy", french)
        myFixture.configureFromExistingVirtualFile(tl.virtualFile)
        val problems = myFixture.doHighlighting().filter { it.description?.startsWith("No script") == true }
        assertEquals(listOf("No script has the string \"Gone\": this translation is not used"), problems.map { it.description })
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("old \"Gone\""))
        myFixture.launchAction(myFixture.findSingleIntention("Remove unused translation"))
        assertEquals(
            "translate french strings:\n\n    # game/script.rpy:3\n    old \"Start\"\n    new \"Commencer\"\n\n    old \"Shown as plain text\"\n    new \"Texte\"\n",
            myFixture.editor.document.text,
        )
    }

    fun testGutterLinksBothWays() {
        myFixture.addFileToProject("game/tl/french/strings.rpy", french)
        val script = myFixture.addFileToProject("game/screens.rpy", "screen s():\n    textbutton _(\"Start\") action Start()\n")
        myFixture.configureFromExistingVirtualFile(script.virtualFile)
        val toTranslation = myFixture.findAllGutters().mapNotNull(GutterMark::getTooltipText)
        assertTrue(toTranslation.toString(), "Translated into french" in toTranslation)

        myFixture.configureFromExistingVirtualFile(myFixture.findFileInTempDir("game/tl/french/strings.rpy"))
        val back = myFixture.findAllGutters().mapNotNull(GutterMark::getTooltipText)
        assertEquals(listOf("Go to the string this translates"), back)
    }
}
