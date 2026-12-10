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
