package com.github.enerccio.renpy

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyCompletionTest : BasePlatformTestCase() {
    private fun complete(text: String): List<String> {
        myFixture.configureByText("a.rpy", text)
        myFixture.completeBasic()
        return myFixture.lookupElementStrings.orEmpty()
    }

    fun testStatementsAtLineStart() {
        val items = complete("label start:\n    pl<caret>\n")
        assertTrue(items.toString(), items.containsAll(listOf("play", "play music", "play sound")))
    }

    fun testScreenStatementsAndProperties() {
        val inBlock = complete("screen hud():\n    textbutton \"Go\":\n        <caret>\n")
        assertTrue(inBlock.toString(), "vbox" in inBlock && "action" in inBlock && "xalign" in inBlock)
        val sameLine = complete("screen hud():\n    text \"x\" si<caret>\n")
        assertTrue(sameLine.toString(), "size" in sameLine)
        assertFalse(sameLine.toString(), "vbox" in sameLine)
        val prefixed = complete("screen hud():\n    textbutton \"x\" hover_backg<caret>\n")
        // A single match is inserted directly.
        assertTrue(prefixed.toString(), "hover_background" in prefixed || myFixture.editor.document.text.contains("hover_background "))
    }

    fun testAtlPropertiesAndWarpers() {
        val items = complete("transform slide:\n    ea<caret>\n")
        assertTrue(items.toString(), items.containsAll(listOf("ease", "easein", "easeout")))
        val props = complete("transform slide:\n    xal<caret>\n")
        assertTrue(props.toString(), "xalign" in props || myFixture.editor.document.text.contains("xalign "))
        val inScreen = complete("screen s():\n    add \"x\":\n        at transform:\n            zo<caret>\n")
        assertTrue(inScreen.toString(), "zoom" in inScreen || myFixture.editor.document.text.contains("zoom "))
    }

    fun testImageAttributes() {
        myFixture.addFileToProject("images.rpy", "image eileen happy = \"e1.png\"\nimage eileen concerned = \"e2.png\"\nimage eileen happy blush = \"e3.png\"\nimage lucy mad = \"l.png\"\n")
        val items = complete("label start:\n    show eileen happy <caret>\n")
        assertEquals(listOf("blush", "concerned"), items.sorted())
    }

    fun testTextTagsAndVariables() {
        myFixture.addFileToProject("vars.rpy", "default player_name = \"Ann\"\n")
        val tags = complete("label start:\n    \"Hello {co<caret>\"\n")
        assertTrue(tags.toString(), "color" in tags || myFixture.editor.document.text.contains("{color"))
        val closing = complete("label start:\n    \"{b}Hi{/<caret>\"\n")
        assertTrue(closing.toString(), "b" in closing && "w" !in closing)
        val vars = complete("label start:\n    \"Hello [play<caret>\"\n")
        assertTrue(vars.toString(), "player_name" in vars || myFixture.editor.document.text.contains("[player_name"))
    }
}
