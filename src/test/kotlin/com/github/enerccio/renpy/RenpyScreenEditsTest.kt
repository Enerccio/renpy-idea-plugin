package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyScreenEdits
import com.github.enerccio.renpy.designer.RenpyScreenEdits.Edit
import junit.framework.TestCase

/** The designer's changes to screen code: only the text they must, and refused when not safe. */
class RenpyScreenEditsTest : TestCase() {
    private fun apply(text: String, edit: Edit?): String {
        assertNotNull("no edit", edit)
        return text.substring(0, edit!!.start) + edit.text + text.substring(edit.end)
    }

    private val screen = """
        screen s():
            vbox:
                xpos 10
                xpos_offset 3
                textbutton "Go # not a comment" action Start() xalign 0.5  # a comment
                text "A":
                    size 20
            frame:
                has vbox
                text "B"
            null height 5
        """.trimIndent() + "\n"

    fun testSetChangesOnlyTheValue() {
        assertEquals(screen.replace("xpos 10", "xpos 25"), apply(screen, RenpyScreenEdits.setProperty(screen, 3, "xpos", "10", "25")))
        // `xpos` is not the start of `xpos_offset`.
        assertEquals(screen.replace("xpos_offset 3", "xpos_offset 4"), apply(screen, RenpyScreenEdits.setProperty(screen, 4, "xpos_offset", "3", "4")))
        // A `#` inside a string is not a comment; the real comment stays.
        assertEquals(screen.replace("xalign 0.5  # a comment", "xalign 1.0  # a comment"), apply(screen, RenpyScreenEdits.setProperty(screen, 5, "xalign", "0.5", "1.0")))
        assertEquals(screen.replace("action Start()", "action Quit()"), apply(screen, RenpyScreenEdits.setProperty(screen, 5, "action", "Start()", "Quit()")))
    }

    fun testSetRefusesWhatItCannotFind() {
        assertNull("not on that line", RenpyScreenEdits.setProperty(screen, 4, "xpos", "10", "25"))
        assertNull("another value", RenpyScreenEdits.setProperty(screen, 3, "xpos", "1", "25"))
        assertNull("in a string", RenpyScreenEdits.setProperty(screen, 5, "a", "comment", "x"))
        val commented = "screen c():\n    text \"x\"  # size 9\n"
        assertNull("in the comment", RenpyScreenEdits.setProperty(commented, 2, "size", "9", "10"))
        assertNull("no value", RenpyScreenEdits.setProperty(screen, 3, "xpos", "10", " "))
        assertNull("spans lines", RenpyScreenEdits.setProperty(screen, 3, "xpos", "10", "1\n2"))
    }

    fun testRemove() {
        // Alone on its line: the line goes.
        assertEquals(screen.replace("        xpos 10\n", ""), apply(screen, RenpyScreenEdits.removeProperty(screen, 3, "xpos", "10")))
        // Among others: it and its space go.
        assertEquals(screen.replace(" xalign 0.5", ""), apply(screen, RenpyScreenEdits.removeProperty(screen, 5, "xalign", "0.5")))
        assertEquals(screen.replace(" action Start()", ""), apply(screen, RenpyScreenEdits.removeProperty(screen, 5, "action", "Start()")))
        assertEquals(screen.replace("null height 5", "null"), apply(screen, RenpyScreenEdits.removeProperty(screen, 11, "height", "5")))
    }

    fun testAdd() {
        // A statement with a block: a line of its own, at the block's indentation.
        assertEquals(screen.replace("    vbox:\n", "    vbox:\n        spacing 4\n"), apply(screen, RenpyScreenEdits.addProperty(screen, 2, "spacing", "4")))
        assertEquals(screen.replace("    text \"A\":\n", "    text \"A\":\n            color \"#fff\"\n"),
            apply(screen, RenpyScreenEdits.addProperty(screen, 6, "color", "\"#fff\"")))
        // Without a block: at the end of the statement, before a comment.
        assertEquals(screen.replace("xalign 0.5  # a comment", "xalign 0.5 yalign 1.0  # a comment"), apply(screen, RenpyScreenEdits.addProperty(screen, 5, "yalign", "1.0")))
        assertEquals(screen.replace("text \"B\"", "text \"B\" size 12"), apply(screen, RenpyScreenEdits.addProperty(screen, 10, "size", "12")))
        // The last line of a file without a final line break.
        val last = "screen t():\n    text \"x\""
        assertEquals("screen t():\n    text \"x\" bold True", apply(last, RenpyScreenEdits.addProperty(last, 2, "bold", "True")))
        // An empty block header at the end gets a deeper line.
        val empty = "screen u():"
        assertEquals("screen u():\n    modal True\n", apply(empty, RenpyScreenEdits.addProperty(empty, 1, "modal", "True")))
        assertNull("not a name", RenpyScreenEdits.addProperty(screen, 2, "x pos", "1"))
        assertNull("no line", RenpyScreenEdits.addProperty(screen, 99, "xpos", "1"))
    }
}
