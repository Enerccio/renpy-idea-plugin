package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyScenePlan
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyScenePlanTest : BasePlatformTestCase() {
    private fun planAt(text: String, marker: String): List<String> {
        val file = myFixture.configureByText("script.rpy", text)
        return RenpyScenePlan.statementsAt(file, text.indexOf(marker)).map { "${it.line}: ${it.text}" }
    }

    /** From the last `scene` on the way to the caret, through labels as the story falls through them. */
    fun testStatementsOnTheWayToTheCaret() {
        val text = """
            label start:
                scene bg old
                show a
                scene bg room
                show eileen happy:
                    xalign 0.2
                show screen hud
                menu:
                    "Left":
                        show lucy at left
                        "Hi."
                    "Right":
                        show lucy at right
                        "There."
                if flag:
                    hide eileen
            label next:
                show eileen sad
                "Here."
        """.trimIndent() + "\n"
        // In the second choice: the first choice's show is not on the way.
        assertEquals(
            listOf("4: scene bg room", "5: show eileen happy:\n    xalign 0.2", "13: show lucy at right"),
            planAt(text, "\"There.\""),
        )
        // In the next label: neither choice nor the `if` are on the way; the label before is.
        assertEquals(listOf("4: scene bg room", "5: show eileen happy:\n    xalign 0.2", "18: show eileen sad"), planAt(text, "\"Here.\""))
        // On a show line itself: that show is part of it.
        assertEquals(listOf("4: scene bg room", "5: show eileen happy:\n    xalign 0.2"), planAt(text, "show eileen happy"))
        // Before any scene: what was shown so far.
        assertEquals(listOf("2: scene bg old"), planAt(text, "scene bg old"))
    }

    /** Dragging writes `xpos`/`ypos` into the statement's ATL block, which is applied over its `at` list. */
    fun testWithPosition() {
        assertEquals("show eileen happy:\n    xpos 0.3 ypos 1.0", RenpyScenePlan.withPosition("show eileen happy", "", "0.3", "1.0"))
        assertEquals("show eileen at left with dissolve:\n        xpos 0.3 ypos 1.0",
            RenpyScenePlan.withPosition("show eileen at left with dissolve", "    ", "0.3", "1.0"))
        // A comment stays after the colon.
        assertEquals("show eileen: # her\n    xpos 0.3 ypos 1.0", RenpyScenePlan.withPosition("show eileen # her", "", "0.3", "1.0"))
        // A line that only sets the position is replaced; otherwise the position comes first in the block.
        assertEquals("show eileen:\n        xpos 0.3 ypos 1.0\n        zoom 2",
            RenpyScenePlan.withPosition("show eileen:\n        xpos 0.5 ypos 0.9\n        zoom 2", "    ", "0.3", "1.0"))
        assertEquals("show eileen:\n        xpos 0.3 ypos 1.0\n        linear 1.0 xpos 0.8",
            RenpyScenePlan.withPosition("show eileen:\n        linear 1.0 xpos 0.8", "    ", "0.3", "1.0"))
        assertEquals("0.31", RenpyScenePlan.fraction(396.8, 1280))
        assertEquals("1.0", RenpyScenePlan.fraction(720.0, 720))
    }
}
