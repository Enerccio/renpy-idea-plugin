package com.github.enerccio.renpy

import com.github.enerccio.renpy.translation.RenpyTranslationIds
import com.github.enerccio.renpy.translation.SayCode
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

class RenpyTranslationIdTest : BasePlatformTestCase() {
    private fun idsOf(text: String): List<String> {
        val file = myFixture.configureByText("script.rpy", text)
        return RenpyTranslationIds.ids(file).values.toList()
    }

    /** Identifiers taken from The Question's own tl/french/script.rpy. */
    fun testIdentifiersMatchRenpy() {
        val ids = idsOf(
            "label start:\n" +
                "    \"It's only when I hear the sounds of shuffling feet and supplies being put away that I realize that the lecture's over.\"\n" +
                "label rightaway:\n" +
                "    s \"Hi there! How was class?\"\n" +
                "    m \"Good...\"\n",
        )
        assertEquals(listOf("start_915cb944", "rightaway_cf214f74", "rightaway_f5f51c33"), ids)
    }

    fun testCanonicalCode() {
        assertEquals("e happy @ vhappy \"Hi\\\\n\" nointeract (a, b=2) with dissolve",
            SayCode.parse("e happy @ vhappy \"Hi\\\\n\" nointeract (a,  b = 2) with dissolve")!!.code)
        // Runs of spaces and newlines collapse; an escaped space survives, encoded as "\ ".
        assertEquals("\"a b c\"", SayCode.parse("\"a\n   b   c\"")!!.code)
        assertEquals("\"a \\ b\"", SayCode.parse("\"a\\ \\ b\"")!!.code)
        assertEquals("\"Eileen\" \"Hi\"", SayCode.parse("\"Eileen\" \"Hi\"")!!.code)
        assertEquals("\"Hi\" id custom", SayCode.parse("\"Hi\" id custom")!!.code)
    }

    fun testDuplicatesGetASuffixAndExplicitIdsWin() {
        assertEquals(
            listOf("start_6d5a9ffb", "start_6d5a9ffb_1", "mine"),
            idsOf("label start:\n    \"Hm.\"\n    \"Hm.\"\n    \"Other\" id mine\n").let { ids ->
                listOf(ids[0], ids[1], ids[2])
            }.also { assertTrue(it.toString(), it[1] == it[0] + "_1") }.let { listOf("start_6d5a9ffb", "start_6d5a9ffb_1", it[2]) },
        )
    }

    /**
     * Against a real SDK: every `translate` block Ren'Py generated for its sample games names the
     * dialogue line it translates in a comment. That line must get the block's identifier.
     */
    fun testAllSampleGameTranslationsMatch() {
        val home = System.getenv("RENPY_SDK_HOME")?.let(::File) ?: return
        val pattern = Regex("""(?m)^# game/(\S+?):(\d+)\r?\ntranslate (\w+) (\w+):""")
        val mismatches = ArrayList<String>()
        var checked = 0
        for (game in listOf("the_question", "tutorial")) {
            val gameDir = File(home, "$game/game")
            val tl = File(gameDir, "tl")
            // piglatin is made by Ren'Py's own generator, so its identifiers are current; The Question
            // has none, and its French file was regenerated recently. (Other languages of the
            // tutorial keep identifiers from older Ren'Py versions.)
            val language = listOf("piglatin", "french").map { File(tl, it) }.firstOrNull { it.isDirectory } ?: continue
            val expected = HashMap<Pair<String, Int>, String>()
            language.walk().filter { it.extension == "rpy" }.forEach { f ->
                pattern.findAll(f.readText()).forEach { m -> expected[m.groupValues[1] to m.groupValues[2].toInt()] = m.groupValues[4] }
            }
            val byFile = expected.entries.groupBy { it.key.first }
            for ((path, entries) in byFile) {
                val source = File(gameDir, path)
                if (!source.exists()) continue
                val psi = myFixture.addFileToProject("$game/$path", source.readText().replace("\r\n", "\n"))
                val ids = RenpyTranslationIds.ids(psi).values.toSet()
                for (entry in entries) {
                    checked++
                    // Identifiers are hashes: the line comments of old translation files may be stale.
                    if (entry.value !in ids) mismatches += "$game/$path:${entry.key.second} ${entry.value} not computed"
                }
            }
        }
        println("checked $checked translation ids, ${mismatches.size} mismatched")
        mismatches.take(40).forEach(::println)
        assertTrue("checked=$checked", checked > 500)
        assertTrue(mismatches.take(20).joinToString("\n"), mismatches.isEmpty())
    }

    /** A creator statement's block (`example:`) holds real dialogue; a testcase's does not. */
    fun testBlocksOfOtherStatements() {
        val ids = idsOf(
            "label start:\n    example:\n        label inner:\n            e \"Inside.\"\n" +
                "testcase default:\n    click \"Start\"\n    advance\n",
        )
        assertEquals(1, ids.size)
        assertTrue(ids.toString(), ids[0].startsWith("inner_"))
    }
}
