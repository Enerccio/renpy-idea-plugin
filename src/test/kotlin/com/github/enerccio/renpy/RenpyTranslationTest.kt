package com.github.enerccio.renpy

import com.github.enerccio.renpy.translation.RenpyStaleTranslationInspection
import com.github.enerccio.renpy.translation.RenpyTranslations
import com.github.enerccio.renpy.translation.RenpyUntranslatedDialogueInspection
import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyTranslationTest : BasePlatformTestCase() {
    private val script = "label start:\n    s \"Hi there! How was class?\"\n    m \"Good...\"\n"

    private fun addFrench(vararg ids: String) {
        myFixture.addFileToProject(
            "game/tl/french/script.rpy",
            ids.joinToString("") { "# game/script.rpy:2\ntranslate french $it:\n\n    s \"Salut !\"\n\n" } +
                "translate french strings:\n\n    old \"Sylvie\"\n    new \"Sylvie\"\n",
        )
    }

    fun testIndexKnowsLanguagesAndBlocks() {
        addFrench("start_cf214f74")
        myFixture.addFileToProject("game/tl/italian/script.rpy", "translate italian start_cf214f74:\n    s \"Ciao!\"\n")
        assertEquals(setOf("french", "italian"), RenpyTranslations.languages(project))
        assertEquals(listOf("french", "italian"), RenpyTranslations.translations(project, "start_cf214f74").map { it.language })
        assertTrue(RenpyTranslations.translations(project, "strings").isEmpty())
    }

    fun testUntranslatedDialogue() {
        myFixture.enableInspections(RenpyUntranslatedDialogueInspection())
        addFrench("start_cf214f74")
        myFixture.configureByText("script.rpy", "label start:\n    s \"Hi there! How was class?\"\n    <weak_warning descr=\"Not translated into french\">m \"Good...\"</weak_warning>\n")
        myFixture.checkHighlighting(false, false, true)
    }

    /** Each paragraph of a monologue string has a translation of its own (identifiers from Ren'Py). */
    fun testMonologueIsTranslatedParagraphByParagraph() {
        myFixture.enableInspections(RenpyUntranslatedDialogueInspection(), RenpyStaleTranslationInspection())
        val monologue = "label start:\n    e \"\"\"\n    This is the first paragraph,\n    which goes on   over two lines.\n\n" +
            "    This is the second one.\n    \"\"\"\n"
        addFrench("start_6cbed23f")
        val script = myFixture.addFileToProject("game/script.rpy", monologue)
        myFixture.configureFromExistingVirtualFile(script.virtualFile)
        assertEquals(
            listOf("Not translated into french"),
            myFixture.doHighlighting().mapNotNull { it.description }.filter { it.startsWith("Not translated") },
        )
        // With the second paragraph translated too, nothing is missing, and neither block is stale.
        val tl = myFixture.addFileToProject(
            "game/tl/french/more.rpy", "translate french start_710a95d4:\n    e \"Le second.\"\n",
        )
        assertTrue(myFixture.doHighlighting().none { it.description?.startsWith("Not translated") == true })
        assertNotNull(RenpyTranslations.source(project, "start_710a95d4"))
        myFixture.configureFromExistingVirtualFile(tl.virtualFile)
        assertTrue(myFixture.doHighlighting().none { it.description?.contains("not used") == true })
    }

    fun testNoTranslationsNoReports() {
        myFixture.enableInspections(RenpyUntranslatedDialogueInspection())
        myFixture.configureByText("script.rpy", script)
        myFixture.checkHighlighting(false, false, true)
    }

    fun testStaleTranslation() {
        myFixture.enableInspections(RenpyStaleTranslationInspection())
        myFixture.addFileToProject("game/script.rpy", script)
        val tl = myFixture.addFileToProject(
            "game/tl/french/script.rpy",
            "translate french start_cf214f74:\n    s \"Salut !\"\n\n# game/script.rpy:9\n" +
                "translate french start_00000000:\n    s \"Vieux\"\n\ntranslate french strings:\n    old \"a\"\n    new \"b\"\n",
        )
        myFixture.configureFromExistingVirtualFile(tl.virtualFile)
        val problems = myFixture.doHighlighting().filter { it.description?.contains("not used") == true }
        assertEquals(listOf("No dialogue has the identifier start_00000000: this translation is not used"), problems.map { it.description })
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("start_00000000"))
        myFixture.launchAction(myFixture.findSingleIntention("Remove unused translation"))
        assertEquals("translate french start_cf214f74:\n    s \"Salut !\"\n\ntranslate french strings:\n    old \"a\"\n    new \"b\"\n", myFixture.editor.document.text)
    }

    fun testGutterIconsLinkBothWays() {
        addFrench("start_cf214f74")
        myFixture.configureByText("script.rpy", script)
        val marks: List<GutterMark> = myFixture.findAllGutters()
        assertEquals(listOf("Translated into french (start_cf214f74)"), marks.map { it.tooltipText })
        val tl = myFixture.findFileInTempDir("game/tl/french/script.rpy")
        myFixture.configureFromExistingVirtualFile(tl)
        assertEquals(listOf("Go to the dialogue start_cf214f74 translates"), myFixture.findAllGutters().map { it.tooltipText })
        assertEquals("s \"Hi there! How was class?\"", RenpyTranslations.source(project, "start_cf214f74")?.text)
    }

    fun testLanguageCompletion() {
        addFrench("start_cf214f74")
        myFixture.configureByText("x.rpy", "translate fr<caret>\n")
        myFixture.completeBasic()
        assertTrue(myFixture.editor.document.text.startsWith("translate french "))
    }
}
