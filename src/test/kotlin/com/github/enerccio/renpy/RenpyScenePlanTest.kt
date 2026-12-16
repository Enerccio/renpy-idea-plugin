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

    /** A `scene` keeps the camera: the camera statements before it count. */
    fun testCamera() {
        val text = """
            label start:
                camera:
                    zoom 1.2
                scene bg room
                show eileen happy
                camera at sway
                "Hi."
        """.trimIndent() + "\n"
        assertEquals(listOf("2: camera:\n    zoom 1.2", "4: scene bg room", "5: show eileen happy", "6: camera at sway"), planAt(text, "\"Hi.\""))
        assertEquals(listOf("camera", "scene", "show", "camera"),
            RenpyScenePlan.statementsAt(myFixture.file, text.indexOf("\"Hi.\"")).map { it.kind })
        // The ATL window plays the same, the camera first.
        val plan = RenpyAtlPlan.at(myFixture.file, text.indexOf("\"Hi.\""), "game/script.rpy")!!
        assertEquals(listOf(2, 4, 5, 6), plan.statements.map { it.line })
    }

    /** The file's images (layered too) and transforms, run before the scene so edits show unsaved. */
    fun testDefinitions() {
        val text = """
            define e = Character("Eileen")
            image bg room = "room.png"
            layeredimage eileen:
                always:
                    "eileen_base"
                group face:
                    attribute happy default
                    attribute sad
            init:
                transform t:
                    zoom 2
            label start:
                scene bg room
        """.trimIndent() + "\n"
        val file = myFixture.configureByText("script.rpy", text)
        assertEquals(listOf(2, 3, 10), RenpyScenePlan.definitions(file).map { it.first })
        assertEquals("transform t:\n    zoom 2", RenpyScenePlan.definitions(file).last().second)
        // The ATL window on a layered image: the image, with the attribute at the caret.
        fun plan(marker: String) = RenpyAtlPlan.at(file, text.indexOf(marker), "game/script.rpy")!!
        assertEquals("show eileen sad", plan("attribute sad").statements.last().text)
        assertEquals("layeredimage eileen sad", plan("attribute sad").title)
        assertEquals("show eileen", plan("always").statements.last().text)
        assertEquals(3, plan("always").definitions.single().line)
    }

    /** What the handles write: the block's opening properties, with what else they set kept. */
    fun testZoomRotateAndPositionEdits() {
        assertEquals("show eileen:\n    zoom 1.5", RenpyScenePlan.withZoom("show eileen", "", 1.5))
        assertEquals("show eileen:\n    rotate -30.0", RenpyScenePlan.withRotate("show eileen", "", -30.0))
        // Replaced where the block sets it, the rest of the line kept; not after the block starts moving.
        assertEquals("show eileen:\n    zoom 2.0 xalign 0.5 alpha 0.5\n    linear 1.0 zoom 1.0",
            RenpyScenePlan.withZoom("show eileen:\n    xalign 0.5 zoom 1.2 alpha 0.5\n    linear 1.0 zoom 1.0", "", 2.0))
        assertEquals("show eileen:\n    rotate 45.0 # tilt\n    alpha 0.5",
            RenpyScenePlan.withRotate("show eileen:\n    rotate 10 # tilt\n    alpha 0.5\n    rotate 20", "", 45.0))
        // A position that came from `xalign` keeps its anchor.
        assertEquals("show eileen:\n    xpos 0.3 ypos 1.0 xanchor 1.0",
            RenpyScenePlan.withPosition("show eileen:\n    xalign 1.0", "", "0.3", "1.0"))
        assertEquals("show eileen:\n    xpos 0.3 ypos 1.0 anchor (0.5, 1.0) zoom 2",
            RenpyScenePlan.withPosition("show eileen:\n    align (0.5, 1.0) zoom 2", "", "0.3", "1.0"))
        // A comment line or a deeper line is passed over; a property-like warper is not a property.
        assertEquals("show eileen:\n    zoom 3.0\n    # start\n    ease_quad 1.0 zoom 1.0",
            RenpyScenePlan.withZoom("show eileen:\n    # start\n    ease_quad 1.0 zoom 1.0", "", 3.0))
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
        // The file's images and transforms come first, as the editor has them.
        assertEquals(listOf(1, 6, 9, 14), scene.definitions.map { it.line })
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
