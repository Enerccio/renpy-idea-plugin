package com.github.enerccio.renpy

import com.github.enerccio.renpy.stats.RenpyCount
import com.github.enerccio.renpy.stats.RenpyDialogueStats
import com.github.enerccio.renpy.stats.RenpyStatsTable
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyStatsTest : BasePlatformTestCase() {
    fun testCountsLikeLint() {
        val c = RenpyCount()
        c.add("{b}Hello{/b} [name]!")
        c.add("ドキドキ　する")
        assertEquals(2, c.blocks)
        // Tags stay part of words; the ideographic space separates words, as in Python.
        assertEquals(4, c.words)
        assertEquals(20 + 7, c.characters)
    }

    fun testStatisticsBySpeakerLabelFileAndLanguage() {
        myFixture.addFileToProject("game/characters.rpy", "define s = Character(\"Sylvie\", color=\"#c8ffc8\")\ndefine m = Character(_(\"Me\"))\n")
        myFixture.addFileToProject(
            "game/script.rpy",
            """
            label start:
                "It was a quiet day."
                s "Hi there!"
                menu:
                    "Which way?"
                    "Left.":
                        m "Left it is."
                label .inner:
                    s ""${'"'}
                    First paragraph here.

                    Second one.
                    ""${'"'}
            """.trimIndent() + "\n",
        )
        myFixture.addFileToProject(
            "game/tl/french/script.rpy",
            "translate french start_00000000:\n    s \"Vieux texte\"\n",
        )
        val stats = RenpyDialogueStats.compute(project)
        // The menu caption is not dialogue; the monologue is two blocks.
        assertEquals(5, stats.total.blocks)
        assertEquals(
            setOf("s:3:Sylvie", "m:1:Me", "narrator:1:"),
            stats.speakers.map { "${it.who}:${it.count.blocks}:${it.displayName.orEmpty()}" }.toSet(),
        )
        assertEquals("s", stats.speakers.first().who)
        assertEquals(setOf("start", "start.inner"), stats.labels.map { it.name }.toSet())
        // "First paragraph here." and "Second one."
        assertEquals(5, stats.labels.single { it.name == "start.inner" }.count.words)
        assertEquals(listOf("script.rpy"), stats.files.map { it.file.name })
        assertEquals(1, stats.menus)
        val french = stats.languages.single()
        assertEquals("french", french.language)
        assertEquals(1, french.count.blocks)
        assertEquals(0, french.translatedLines)
        assertEquals(1, french.unusedBlocks)
    }

    fun testCsv() {
        val table = RenpyStatsTable("x", listOf("Name", "Words"), setOf(1))
        table.set(listOf(listOf("a, b", 3), listOf("c\"d", 4)), listOf(null, null))
        assertEquals("Name,Words\n\"a, b\",3\n\"c\"\"d\",4\n", table.toCsv())
    }
}
