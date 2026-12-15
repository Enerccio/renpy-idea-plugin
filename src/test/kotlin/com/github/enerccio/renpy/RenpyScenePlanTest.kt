package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyAtlPlan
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

    /** What the ATL preview animates: the transform, the image or the scene at the caret. */
    fun testAtlPlan() {
        val text = """
            transform bounce(height=100):
                yoffset 0
                easein 0.5 yoffset -height
                repeat
            init:
                transform slide:
                    xalign 0.0
                    linear 1.0 xalign 1.0
            image eileen wave:
                "eileen happy"
                pause 0.5
                "eileen vhappy"
                repeat
            image bg room = "room.png"
            label start:
                scene bg room
                show eileen happy at bounce
                "Hi."
        """.trimIndent() + "\n"
        val file = myFixture.configureByText("script.rpy", text)
        fun plan(marker: String, sample: String = RenpyAtlPlan.SAMPLE) = RenpyAtlPlan.at(file, text.indexOf(marker), "game/script.rpy", sample)

        val bounce = plan("easein")!!
        assertEquals(RenpyAtlPlan.Kind.TRANSFORM, bounce.kind)
        assertEquals("transform bounce", bounce.title)
        assertEquals(listOf("1: transform bounce(height=100):\n    yoffset 0\n    easein 0.5 yoffset -height\n    repeat"),
            bounce.definitions.map { "${it.line}: ${it.text}" })
        assertEquals(listOf("scene ide_atl_background", "show ide_atl_sample at bounce"), bounce.statements.map { it.text })
        assertEquals("show eileen happy at bounce", plan("easein", "eileen happy")!!.statements.last().text)

        // Indented in an `init` block, dedented.
        assertEquals("transform slide:\n    xalign 0.0\n    linear 1.0 xalign 1.0", plan("linear 1.0")!!.definitions.single().text)

        val wave = plan("pause 0.5")!!
        assertEquals(RenpyAtlPlan.Kind.IMAGE, wave.kind)
        assertEquals(9, wave.definitions.single().line)
        assertEquals("show eileen wave", wave.statements.last().text)
        // An image without a block has nothing to animate.
        assertNull(plan("= \"room.png\""))

        val scene = plan("\"Hi.\"")!!
        assertEquals(RenpyAtlPlan.Kind.SCENE, scene.kind)
        assertEquals(listOf(16 to "scene bg room", 17 to "show eileen happy at bounce"), scene.statements.map { it.line to it.text })
        assertTrue(scene.definitions.isEmpty())
    }

    /** A `with` plays from the scene when the game last waited (or last played a transition); a clause from just before. */
    fun testTransitions() {
        val text = """
            label start:
                scene bg room
                show eileen happy
                "Hi."
                show lucy
                hide eileen
                with dissolve
                show eileen sad with fade
                with None
                show bob
                with moveinright
                "Bye."
        """.trimIndent() + "\n"
        val file = myFixture.configureByText("script.rpy", text)
        fun at(marker: String): String? {
            val offset = text.indexOf(marker)
            val statements = RenpyScenePlan.statementsAt(file, offset)
            return RenpyScenePlan.transitionAt(statements, offset)?.let { "${it.expression} from ${it.old} of ${statements.size}" }
        }
        // The game waited at "Hi.": the old scene is the room with Eileen.
        assertEquals("dissolve from 2 of 5", at("with dissolve"))
        assertEquals("fade from 5 of 6", at("show eileen sad"))
        assertNull(at("with None"))
        assertEquals("moveinright from 7 of 9", at("with moveinright"))
        // Elsewhere nothing plays: the transition was over before the caret's line.
        assertNull(at("\"Bye.\""))
        assertNull(at("show lucy"))
        assertEquals(listOf(false, false, true, false, false, false, false, false, false),
            RenpyScenePlan.statementsAt(file, text.indexOf("with moveinright")).map { it.pauseBefore })

        val plan = RenpyAtlPlan.at(file, text.indexOf("with dissolve"), "game/script.rpy")!!
        assertEquals("dissolve at line 7", plan.title)
        assertEquals("dissolve", plan.transition)
        assertEquals(2, plan.old)

        // A `scene` and a fade after dialogue: the fade starts from the scene before (kept in the plan).
        val two = """
            label start:
                scene bg hall
                with fade
                "Class."
                scene bg uni
                with fade
        """.trimIndent() + "\n"
        val file2 = myFixture.configureByText("two.rpy", two)
        val fade = RenpyAtlPlan.at(file2, two.indexOf("with fade", two.indexOf("bg uni")), "game/two.rpy")!!
        assertEquals(listOf("scene bg hall", "with fade", "scene bg uni", "with fade"), fade.statements.map { it.text })
        assertEquals(2, fade.old)
        // On the scene line itself nothing plays, and the plan starts there.
        assertEquals(listOf("scene bg uni"), RenpyAtlPlan.at(file2, two.indexOf("scene bg uni"), "game/two.rpy")!!.statements.map { it.text })
    }
}
