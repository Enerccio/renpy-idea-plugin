package com.github.enerccio.renpy

import com.github.enerccio.renpy.outline.RenpyLoadOrder
import com.github.enerccio.renpy.outline.RenpyScript
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyOutlineTest : BasePlatformTestCase() {
    private fun script(path: String, text: String, common: Boolean = false) =
        RenpyScript(path, myFixture.addFileToProject((if (common) "common/" else "game/") + "$path.rpy", text), common)

    /** Ren'Py's `game_key`: names that start before "A" (digits) load first, then by path. */
    fun testScriptsLoadInRenpysOrder() {
        val paths = listOf("script", "00init", "options", "Zeta", "sub/a", "libs/x/lib", "_private")
        val sorted = paths.sortedWith(compareBy({ RenpyLoadOrder.gameKey(it).first }, { RenpyLoadOrder.gameKey(it).second }))
        assertEquals(listOf("00init", "Zeta", "_private", "libs/x/lib", "options", "script", "sub/a"), sorted)
        // With libs/libs.txt, libraries load first, sorted by their path past `libs/<name>/`.
        val withLibs = paths.sortedWith(compareBy({ RenpyLoadOrder.gameKey(it, hasLibs = true).first }, { RenpyLoadOrder.gameKey(it, hasLibs = true).second }))
        assertEquals("libs/x/lib", withLibs.first())
    }

    /** Priorities as Ren'Py's parser gives them, `init offset` included; ties keep script, then line, order. */
    fun testInitOrder() {
        val a = script(
            "a",
            """
            define e = Character("Eileen")
            define -2 gui.size = 3
            image bg = "bg.png"
            screen 2 hud():
                text "x"
            init offset = 10
            default points = 0
            init -5 python:
                x = 1
            transform 3 slide:
                xalign 0.5
            style big:
                size 40
            label start:
                "Hi."
            python early:
                y = 2
            """.trimIndent() + "\n",
        )
        // `translate x strings` is init code; `translate x python` and `style` run when the language changes.
        val b = script("b", "init python:\n    z = 3\ndefine f = 1\ntranslate french strings:\n    old \"a\"\n    new \"b\"\ntranslate french python:\n    q = 1\n")
        val order = RenpyLoadOrder.initOrder(listOf(a, b)).map { (if (it.early) "early" else it.priority.toString()) + " " + it.script.path + ":" + it.line }
        assertEquals(
            listOf(
                "early a:16", // python early, before everything
                "-500 a:4", // screen: always -500 (the 2 is the screen language)
                "-2 a:2",
                "0 a:1",
                "0 b:1", // same priority: script order, then line order
                "0 b:3",
                "0 b:4",
                "5 a:8", // init -5 + offset 10
                "10 a:7", // default + offset
                "10 a:12", // style at the offset
                "13 a:10", // transform 3 + offset
                "500 a:3", // image: 500
            ),
            order,
        )
    }

    fun testCommonScriptsComeFirstAtAPriority() {
        val common = script("00library", "init -1 python:\n    a = 1\n", common = true)
        val game = script("script", "init -1 python:\n    b = 1\n")
        val order = RenpyLoadOrder.initOrder(listOf(common, game)).map { it.script.path }
        assertEquals(listOf("00library", "script"), order)
    }

    fun testLabelsWithLocalOnes() {
        val s = script("script", "label start:\n    call later from _call_later\n    \"x\"\nlabel .local:\n    return\nlabel later:\n    return\n")
        assertEquals(listOf("start:1", "start.local:4", "later:6"), RenpyLoadOrder.labels(listOf(s)).map { it.name + ":" + it.line })
    }

    /** A `_ren.py` file's Ren'Py statements are in its `"""renpy` blocks; `init label` is a label, not init code. */
    fun testRenPyFilesAndInitLabels() {
        val file = myFixture.addFileToProject(
            "game/db_ren.py",
            "\"\"\"renpy\ninit offset = -100\n\ninit python:\n\"\"\"\n\nx = 1\n\n\"\"\"renpy\ndefine y = 2\n\"\"\"\n",
        )
        val renPy = RenpyScript("db", file, false, "db_ren.py")
        val rpy = script("s", "init label _reset:\n    return\ninit 1 python:\n    z = 1\n")
        val order = RenpyLoadOrder.initOrder(listOf(renPy, rpy)).map { it.priority.toString() + " " + it.script.name + ":" + it.line }
        assertEquals(listOf("-100 db_ren.py:4", "-100 db_ren.py:10", "1 s.rpy:3"), order)
    }
}
