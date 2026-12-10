package com.github.enerccio.renpy

import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyResolveTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject(
            "game/defs.rpy",
            """
            define e = Character("Eileen")
            define flash = Fade(0.1, 0.0, 0.5, color="#fff")
            image eileen happy = "e.png"
            image eileen sad = "e2.png"
            transform midleft:
                xalign 0.25
            screen hud():
                text "hi"
            style big is default:
                size 40
            label chapter2:
                return
            """.trimIndent() + "\n",
        )
        myFixture.addFileToProject("game/images/Bg Park@2.png", "")
    }

    /** Resolves the reference at `<caret>` in [text]. */
    private fun resolveAt(text: String): List<Any> {
        myFixture.configureByText("script.rpy", text)
        val ref = myFixture.file.findReferenceAt(myFixture.caretOffset) ?: error("no reference at caret")
        return (ref as com.intellij.psi.PsiPolyVariantReference).multiResolve(false).mapNotNull { r ->
            when (val el = r.element) {
                is RenpyDeclaration -> "${el.kind.name}:${el.name}"
                is PsiFile -> "file:${el.name}"
                else -> el?.toString()
            }
        }
    }

    fun testLabelAcrossFiles() = assertEquals(listOf("LABEL:chapter2"), resolveAt("label start:\n    jump chap<caret>ter2\n"))

    fun testLocalLabel() = assertEquals(
        listOf("LABEL:.next"),
        resolveAt("label start:\n    jump .ne<caret>xt\n    label .next:\n        return\nlabel other:\n    label .next:\n        return\n"),
    )

    fun testCharacter() = assertEquals(listOf("DEFINE:e"), resolveAt("label start:\n    <caret>e \"Hi\"\n"))
    fun testTransition() = assertEquals(listOf("DEFINE:flash"), resolveAt("label start:\n    with fla<caret>sh\n"))
    fun testTransform() = assertEquals(listOf("TRANSFORM:midleft"), resolveAt("label start:\n    show eileen happy at mid<caret>left\n"))
    fun testScreen() = assertEquals(listOf("SCREEN:hud"), resolveAt("label start:\n    call screen h<caret>ud\n"))
    fun testStyle() = assertEquals(listOf("STYLE:big"), resolveAt("style bigger is b<caret>ig\n"))

    fun testImageExactAttributes() =
        assertEquals(listOf("IMAGE:eileen happy"), resolveAt("label start:\n    show eileen ha<caret>ppy\n"))

    fun testImageTagOnlyMatchesAll() =
        assertEquals(setOf("IMAGE:eileen happy", "IMAGE:eileen sad"), resolveAt("label start:\n    hide eil<caret>een\n").toSet())

    fun testAutomaticImageFromImagesFolder() =
        assertEquals(listOf("file:Bg Park@2.png"), resolveAt("label start:\n    scene bg p<caret>ark\n"))

    fun testUnresolved() = assertEquals(emptyList<Any>(), resolveAt("label start:\n    jump nowh<caret>ere\n"))

    fun testCompletionOffersLabels() {
        myFixture.configureByText("script.rpy", "label start:\n    jump ch<caret>\n")
        myFixture.completeBasic()
        assertEquals("label start:\n    jump chapter2\n", myFixture.editor.document.text)
    }

    fun testCompletionOffersImages() {
        myFixture.configureByText("script.rpy", "label start:\n    show <caret>\n")
        // `show ` with nothing typed yet has no reference element; type a prefix first.
        myFixture.type("eileen s")
        myFixture.completeBasic()
        assertEquals("label start:\n    show eileen sad\n", myFixture.editor.document.text)
    }

    fun testRenameLabelUpdatesJumps() {
        myFixture.configureByText("script.rpy", "label start:\n    jump chapter2\n    call chapter2\n")
        val decl = myFixture.findElementByText("chapter2", RenpyReferenceElement::class.java).reference.resolve()!!
        myFixture.renameElement(decl, "chapter_two")
        assertEquals("label start:\n    jump chapter_two\n    call chapter_two\n", myFixture.editor.document.text)
    }

    fun testRenameLocalLabel() {
        myFixture.configureByText("script.rpy", "label start:\n    jump .next\n    label .next:\n        return\n")
        val decl = myFixture.findElementByText(".next", RenpyReferenceElement::class.java).reference.resolve()!!
        myFixture.renameElement(decl, ".after")
        assertEquals("label start:\n    jump .after\n    label .after:\n        return\n", myFixture.editor.document.text)
    }

    fun testFindUsages() {
        myFixture.configureByText("script.rpy", "label start:\n    jump chapter2\n    call chapter2\n")
        val decl = myFixture.findElementByText("chapter2", RenpyReferenceElement::class.java).reference.resolve()!!
        assertEquals(2, myFixture.findUsages(decl).size)
    }
}

class RenpyInspectionTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.enableInspections(
            com.github.enerccio.renpy.inspection.RenpyUndefinedReferenceInspection(),
            com.github.enerccio.renpy.inspection.RenpyDuplicateDeclarationInspection(),
        )
    }

    fun testUndefinedLabelAndScreen() {
        myFixture.configureByText(
            "script.rpy",
            "label start:\n    jump <warning descr=\"Label 'nowhere' is not defined\">nowhere</warning>\n" +
                "    call screen <warning descr=\"Screen 'missing' is not defined\">missing</warning>\n    jump start\n",
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testDuplicates() {
        myFixture.addFileToProject("other.rpy", "label start:\n    return\ndefault score = 0\ndefine x = 1\ndefine config.keymap += []\n")
        myFixture.configureByText(
            "script.rpy",
            "label <error descr=\"Label 'start' is also defined at other.rpy:1\">start</error>:\n    return\n" +
                "default <error descr=\"Default 'score' is also defined at other.rpy:3\">score</error> = 1\n" +
                "define <warning descr=\"Define 'x' is also defined at other.rpy:4\">x</warning> = 2\n" +
                "define config.keymap += []\n",
        )
        myFixture.checkHighlighting(true, false, true)
    }
}
