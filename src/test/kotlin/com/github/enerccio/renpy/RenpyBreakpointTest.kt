package com.github.enerccio.renpy

import com.github.enerccio.renpy.debug.RenpyBreakpointLine
import com.github.enerccio.renpy.debug.RenpyBreakpointLines
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyBreakpointTest : BasePlatformTestCase() {
    fun testLineKinds() {
        val text = """
            # comment
            define e = Character("E")
            init python:
                x = 1

                def f():
                    return 2
            label start:
                ${'$'} x += 1
                e "Hello
                   there"
                show eileen happy
                python:
                    y = f()
        """.trimIndent() + "\n"
        val file = myFixture.configureByText("a.rpy", text).virtualFile
        val kinds = (0 until text.lines().size - 1).map { line -> RenpyBreakpointLines.kind(project, file, line).name.first() }
        // # define init x blank def return label $ say continuation show python y
        assertEquals("NSSPNPPSPSNSSP", kinds.joinToString(""))
        assertEquals(RenpyBreakpointLine.NONE, RenpyBreakpointLines.kind(project, file, 99))
    }
}
