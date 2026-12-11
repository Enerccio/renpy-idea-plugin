package com.github.enerccio.renpy

import com.github.enerccio.renpy.editor.RenpyIndentation
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyIndentationTest : BasePlatformTestCase() {
    private fun normalized(text: String, step: Int = 4): String =
        (RenpyIndentation.normalize(text, step) as RenpyIndentation.Result.Normalized).text

    fun testBlocksGetFourSpacesALevel() {
        val source = """
            |label start:
            |  # A comment at the block's column.
            |  e "Hello"
            |  menu:
            |          "Left":
            |             jump left
            |          "Right":
            |
            |             ${'$'} x = foo(1,
            |                    2)
            |             e "A string that
            |   goes on"
            |  python:
            |   if x:
            |           y = ""${'"'}keep
            |     this""${'"'}
            |   z = 1
            |# Top level.
            |label left:
            |	return
            |""".trimMargin()
        val expected = """
            |label start:
            |    # A comment at the block's column.
            |    e "Hello"
            |    menu:
            |        "Left":
            |            jump left
            |        "Right":
            |
            |            ${'$'} x = foo(1,
            |                   2)
            |            e "A string that
            |   goes on"
            |    python:
            |        if x:
            |            y = ""${'"'}keep
            |     this""${'"'}
            |        z = 1
            |# Top level.
            |label left:
            |    return
            |""".trimMargin()
        assertEquals(expected, normalized(source))
        assertEquals(expected, normalized(expected))
    }

    fun testWhatRenpyRejectsIsLeftAlone() {
        val mismatch = RenpyIndentation.normalize("label a:\n    e \"x\"\n  e \"y\"\n")
        assertTrue(mismatch is RenpyIndentation.Result.Problem)
        assertEquals(2, (mismatch as RenpyIndentation.Result.Problem).line)
        assertTrue(RenpyIndentation.normalize("  label a:\n    return\n") is RenpyIndentation.Result.Problem)
        assertTrue(RenpyIndentation.normalize("label a:\n    \$ x = (1,\n") is RenpyIndentation.Result.Problem)
    }

    fun testCommentsAndBlankLinesFollowTheirBlock() {
        assertEquals(
            "label a:\n    if x:\n        pass\n    # back at the label's block\n    return\n",
            normalized("label a:\n  if x:\n     pass\n  # back at the label's block\n  return\n"),
        )
        // A byte order mark stays; whitespace-only lines become empty.
        assertEquals("\uFEFFlabel a:\n    return\n\n", normalized("\uFEFFlabel a:\n  return\n  \n"))
    }
}
