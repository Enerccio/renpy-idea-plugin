package com.github.enerccio.renpy

import com.github.enerccio.renpy.flow.RenpyDialogueText
import com.github.enerccio.renpy.flow.RenpyFlowEdgeKind
import com.github.enerccio.renpy.flow.RenpyFlowGraph
import com.github.enerccio.renpy.flow.RenpyFlowLayout
import com.github.enerccio.renpy.flow.RenpyUnreachedLabelInspection
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyFlowTest : BasePlatformTestCase() {
    private fun edges(g: RenpyFlowGraph) =
        g.edges.map { "${it.from}->${it.to}:${it.kind.name.lowercase()}" + (it.caption?.let { c -> "[$c]" } ?: "") + (if (it.conditional) "?" else "") }.sorted()

    fun testEdgesOfEveryKind() {
        myFixture.addFileToProject(
            "game/script.rpy",
            """
            label start:
                e "Hello there, friend."
                menu:
                    "Go left.":
                        jump left
                    "Go right.":
                        call right
                        jump ending
                if flag:
                    jump ending
            label left:
                "Left."
            label right:
                "Right."
                return
            label ending:
                "The end."
                return
            label orphan:
                "Nobody comes here."
                return
            screen hud():
                textbutton "Restart" action Jump("start")
            """.trimIndent() + "\n",
        )
        myFixture.addFileToProject("game/tl/french/script.rpy", "label start_fr:\n    jump start\n")
        val g = RenpyFlowGraph.build(project)
        assertEquals(
            listOf(
                "hud->start:action",
                "left->right:fallthrough",
                // The jump and call of the second choice carry its text.
                "start->ending:choice[Go right.]",
                "start->ending:jump?",
                "start->left:choice[Go left.]",
                // `if flag: jump ending` has no else: start can run on into left.
                "start->left:fallthrough",
                "start->right:call[Go right.]",
            ).sorted(),
            edges(g),
        )
        assertEquals(listOf("orphan"), g.unreached().map { it.name })
        assertEquals(1, g.label("start")!!.dialogueLines)
        assertEquals(3, g.label("start")!!.words)
        assertNull("translations are not part of the story", g.label("start_fr"))
        assertTrue(g.toDot().contains("\"start\" -> \"left\" [style=solid, label=\"Go left.\"]"))
    }

    fun testFallThroughStopsAtJumpReturnAndFullMenus() {
        myFixture.addFileToProject(
            "game/script.rpy",
            """
            label a:
                menu:
                    "x":
                        jump c
                    "y":
                        return
            label b:
                if x:
                    jump c
                else:
                    return
            label c:
                "c"
            label d:
                "d"
            """.trimIndent() + "\n",
        )
        val g = RenpyFlowGraph.build(project)
        assertEquals(listOf("c->d:fallthrough"), edges(g).filter { it.contains("fallthrough") })
    }

    fun testLayoutPutsTheStoryInLayersAndLoopsBack() {
        myFixture.addFileToProject(
            "game/script.rpy",
            "label start:\n    jump a\nlabel a:\n    jump b\nlabel b:\n    jump start\n",
        )
        val g = RenpyFlowGraph.build(project)
        val layout = RenpyFlowLayout(g, { 100.0 })
        assertEquals(listOf(listOf("start"), listOf("a"), listOf("b")), layout.layers.map { l -> l.map { it.name } })
        assertEquals(listOf("b->start"), layout.backEdges.map { "${it.from}->${it.to}" })
        assertTrue(layout.bounds.getValue(g.label("a")!!).y > layout.bounds.getValue(g.label("start")!!).y)
        assertEquals(RenpyFlowEdgeKind.JUMP, layout.backEdges.single().kind)
    }

    fun testUnreachedLabelInspection() {
        myFixture.enableInspections(RenpyUnreachedLabelInspection())
        myFixture.configureByText("script.rpy", "label start:\n    return\nlabel <weak_warning descr=\"Nothing leads to label 'lost'\">lost</weak_warning>:\n    return\n")
        myFixture.checkHighlighting(false, false, true)
    }

    fun testWordCount() {
        assertEquals(4, RenpyDialogueText.wordCount("{b}Hello{/b} [name], how's {{it}}?"))
    }

    /** `call expression` with a name from a string: the label is not reported as unreached. */
    fun testLabelsNamedInStringsCountAsReachedFromPython() {
        myFixture.addFileToProject(
            "game/script.rpy",
            "define chapters = [ Chapter(\"intro\") ]\nlabel start:\n    call expression chapters[0].label\n    jump finale\nlabel finale:\n    return\nlabel intro:\n    return\nlabel lost:\n    return\n",
        )
        val g = RenpyFlowGraph.build(project)
        assertEquals(listOf("lost"), g.unreached().map { it.name })
        assertTrue(g.fromPython(g.label("intro")!!))
        val layout = RenpyFlowLayout(g, { 100.0 })
        // No edges at all: in the rows under the story.
        assertTrue(layout.bounds.getValue(g.label("lost")!!).y > layout.bounds.getValue(g.label("start")!!).y)
    }
}
