package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyScreenEdits
import com.github.enerccio.renpy.designer.RenpyScreenLayout
import com.github.enerccio.renpy.designer.RenpyScreenLayout.Add
import com.github.enerccio.renpy.designer.RenpyScreenLayout.Area
import com.github.enerccio.renpy.designer.RenpyScreenLayout.Set
import com.github.enerccio.renpy.designer.RenpyScreenPreview.Property
import junit.framework.TestCase

/** Dragging and dropping in the designer: what it changes in the script. */
class RenpyScreenLayoutTest : TestCase() {
    private val widget = Area(100.0, 50.0)
    private val parent = Area(1100.0, 650.0)
    private fun p(name: String, value: String, line: Int = 3) = Property(name, value, line)

    fun testMoveChangesThePositionItHas() {
        assertEquals(listOf(Set("xpos", "10", "35", 3)), RenpyScreenLayout.move(listOf(p("xpos", "10")), 25.0, 0.2, widget, parent))
        assertEquals(listOf(Set("pos", "(10, 20)", "(35, 15)", 3)), RenpyScreenLayout.move(listOf(p("pos", "(10, 20)")), 25.0, -5.0, widget, parent))
        // A fraction stays one: 0.5 of 1100 plus 110 pixels.
        assertEquals(listOf(Set("xpos", "0.5", "0.6", 3)), RenpyScreenLayout.move(listOf(p("xpos", "0.5")), 110.0, 0.0, widget, parent))
        // Align: the same move on screen, in the room the widget has (1000 by 600).
        assertEquals(listOf(Set("align", "(0.5, 0.5)", "(0.6, 0.4)", 4)),
            RenpyScreenLayout.move(listOf(p("align", "(0.5, 0.5)", 4)), 100.0, -60.0, widget, parent))
        assertEquals(listOf(Set("xalign", "1.0", "1.0", 3)), RenpyScreenLayout.move(listOf(p("xalign", "1.0")), 40.0, 0.0, widget, parent))
        assertEquals(listOf(Set("xoffset", "-3", "7", 3)), RenpyScreenLayout.move(listOf(p("xoffset", "-3")), 10.0, 0.0, widget, parent))
    }

    fun testMoveAddsAnOffsetOtherwise() {
        // Nothing, an expression, or one its vbox decides: an offset.
        assertEquals(listOf(Add(listOf("xoffset" to "12", "yoffset" to "-8"))), RenpyScreenLayout.move(emptyList(), 12.4, -8.0, widget, parent))
        assertEquals(listOf(Add(listOf("xoffset" to "5"))), RenpyScreenLayout.move(listOf(p("xpos", "gui.navigation_xpos")), 5.0, 0.0, widget, parent))
        assertEquals(listOf(Set("xpos", "10", "15", 3), Add(listOf("yoffset" to "20"))),
            RenpyScreenLayout.move(listOf(p("xpos", "10"), p("ypos", "40")), 5.0, 20.0, widget, parent, stacked = "y"))
        assertEquals(listOf(Set("offset", "(0, 0)", "(5, 20)", 3)),
            RenpyScreenLayout.move(listOf(p("pos", "(1, 2)"), p("offset", "(0, 0)")), 5.0, 20.0, widget, parent, stacked = "xy"))
        assertEquals(emptyList<Any>(), RenpyScreenLayout.move(listOf(p("xpos", "10")), 0.3, 0.0, widget, parent))
    }

    fun testResize() {
        assertEquals(listOf(Add(listOf("xsize" to "130", "ysize" to "40"))), RenpyScreenLayout.resize(emptyList(), 30.0, -10.0, widget, parent))
        assertEquals(listOf(Set("xysize", "(100, 50)", "(130, 50)", 3)), RenpyScreenLayout.resize(listOf(p("xysize", "(100, 50)")), 30.0, 0.0, widget, parent))
        assertEquals(listOf(Set("width", "100", "90", 3)), RenpyScreenLayout.resize(listOf(p("width", "100")), -10.0, 0.0, widget, parent))
        assertEquals(listOf(Set("xsize", "0.1", "0.2", 3)), RenpyScreenLayout.resize(listOf(p("xsize", "0.1")), 120.0, 0.0, widget, parent))
        // Never below a pixel.
        assertEquals(listOf(Add(listOf("xsize" to "1"))), RenpyScreenLayout.resize(emptyList(), -500.0, 0.0, widget, parent))
    }

    private fun apply(text: String, edits: List<RenpyScreenEdits.Edit>?): String {
        assertNotNull("no edit", edits)
        return RenpyScreenEdits.applyAll(text, edits!!)
    }

    private val screen = """
        screen s():
            vbox:
                xpos 10
                text "A"

                text "B"
            fixed
            hbox xalign 0.5  # row
        label next:
            "x"
        """.trimIndent() + "\n"

    fun testInsertChild() {
        // At the end of the block (after its last line, not the blank one).
        assertEquals(screen.replace("        text \"B\"\n", "        text \"B\"\n        null height 4\n"),
            apply(screen, RenpyScreenEdits.insertChild(screen, 2, null, listOf("null height 4"))))
        // Before a child, with the snippet's own block.
        assertEquals(screen.replace("        text \"B\"\n", "        frame:\n            text \"C\"\n        text \"B\"\n"),
            apply(screen, RenpyScreenEdits.insertChild(screen, 2, 6, listOf("frame:", "    text \"C\""))))
        // A statement without a block gets one (before its comment).
        assertEquals(screen.replace("    fixed\n", "    fixed:\n        text \"D\"\n"),
            apply(screen, RenpyScreenEdits.insertChild(screen, 7, null, listOf("text \"D\""))))
        assertEquals(screen.replace("    hbox xalign 0.5  # row\n", "    hbox xalign 0.5:  # row\n        text \"E\"\n"),
            apply(screen, RenpyScreenEdits.insertChild(screen, 8, null, listOf("text \"E\""))))
        // The screen: after its last statement, not in the label after it.
        assertEquals(screen.replace("  # row\n", "  # row\n    text \"F\"\n"),
            apply(screen, RenpyScreenEdits.insertChild(screen, 1, null, listOf("text \"F\""))))
        assertNull("before a line outside the block", RenpyScreenEdits.insertChild(screen, 2, 9, listOf("text \"G\"")))
    }

    private fun n(kind: String, line: Int, vararg children: com.github.enerccio.renpy.designer.RenpyScreenPreview.Node) =
        com.github.enerccio.renpy.designer.RenpyScreenPreview.Node(kind, kind, "game/s.rpy", line, emptyList(), children.toList())
    private fun box(line: Int, x: Double, y: Double, w: Double, h: Double) =
        com.github.enerccio.renpy.designer.RenpyScreenPreview.Box("game/s.rpy", line, "X", x, y, w, h)

    fun testDrop() {
        val a = n("text", 3); val b = n("text", 4); val c = n("textbutton", 5)
        val vbox = n("vbox", 2, a, b, c)
        val inFixed = n("text", 7)
        val fixed = n("fixed", 6, inFixed)
        val screen = n("screen", 1, vbox, fixed)
        val boxes = listOf(
            box(2, 100.0, 100.0, 200.0, 300.0), box(3, 100.0, 100.0, 100.0, 50.0), box(4, 100.0, 150.0, 100.0, 50.0), box(5, 100.0, 200.0, 150.0, 50.0),
            box(6, 500.0, 100.0, 400.0, 400.0), box(7, 520.0, 120.0, 50.0, 20.0),
        )
        // In the vbox: before the first child below the point (b's middle is at 175).
        assertEquals(RenpyScreenLayout.Drop(vbox, b, null), RenpyScreenLayout.drop(screen, boxes, 150.0, 160.0, 1280, 720))
        assertEquals(RenpyScreenLayout.Drop(vbox, null, null), RenpyScreenLayout.drop(screen, boxes, 150.0, 380.0, 1280, 720))
        // A text is no container: the fixed around it, at the point in the fixed.
        assertEquals(RenpyScreenLayout.Drop(fixed, null, 30 to 25), RenpyScreenLayout.drop(screen, boxes, 530.0, 125.0, 1280, 720))
        // Nothing there: the screen.
        assertEquals(RenpyScreenLayout.Drop(screen, null, 1000 to 650), RenpyScreenLayout.drop(screen, boxes, 1000.0, 650.0, 1280, 720))
        assertEquals(listOf("vbox pos (3, 4):", "    text \"x\""), RenpyScreenLayout.placed(listOf("vbox:", "    text \"x\""), 3 to 4))
        assertEquals(listOf("text \"x\" pos (3, 4)"), RenpyScreenLayout.placed(listOf("text \"x\""), 3 to 4))
    }

    fun testInsertAfterHas() {
        val text = "screen h():\n    frame:\n        has vbox\n        text \"A\"\n    text \"B\"\n"
        assertEquals(text.replace("text \"A\"\n", "text \"A\"\n        text \"C\"\n"),
            apply(text, RenpyScreenEdits.insertChild(text, 3, null, listOf("text \"C\""))))
        assertEquals(text.replace("        text \"A\"\n", "        text \"C\"\n        text \"A\"\n"),
            apply(text, RenpyScreenEdits.insertChild(text, 3, 4, listOf("text \"C\""))))
    }
}
