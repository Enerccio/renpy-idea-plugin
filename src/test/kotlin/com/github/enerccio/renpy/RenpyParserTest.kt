package com.github.enerccio.renpy

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyRefKind
import com.github.enerccio.renpy.psi.RenpyReferenceElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

class RenpyParserTest : BasePlatformTestCase() {
    private fun parse(text: String): PsiFile =
        PsiFileFactory.getInstance(project).createFileFromText("a.rpy", RenpyFileType, text)

    private fun errors(file: PsiFile) = PsiTreeUtil.findChildrenOfType(file, PsiErrorElement::class.java)
        .map { "${it.errorDescription} at line ${file.text.substring(0, it.textOffset).count { c -> c == '\n' } + 1}" }

    private fun decls(file: PsiFile) = PsiTreeUtil.findChildrenOfType(file, RenpyDeclaration::class.java)
        .map { "${it.kind.name}:${it.indexKey}" + if (it.isCharacter) "*" else "" }

    private fun refs(file: PsiFile) = PsiTreeUtil.findChildrenOfType(file, RenpyReferenceElement::class.java)
        .map { "${it.kind.name}:${it.refName}" }

    private val sample = """
        define e = Character("Eileen", color="#c8ffc8")
        default points = 0
        image eileen happy = "eileen_happy.png"
        image bg room:
            "room.png"
            zoom 1.5
        transform slide(x=0):
            xalign x
            linear 1.0 xalign 1.0
        style big is default:
            size 40
        screen hud():
            text "[points]" style "big"
            use stats
        init python:
            score = 1
            def helper():
                inner = 2
                return inner
            class Thing:
                pass
        init -1 python in mystore:
            other = 3

        label start:
            scene bg room with fade
            show eileen happy at slide(0.5), left
            e "Hello, \
        world!"
            e happy "Again."
            "Narration."
            play music "theme.ogg"
            $ points += 1
            menu chooser:
                "Pick one."
                "A":
                    jump .later
                "B" if points > 0:
                    call screen hud
            call other_label from _call_1
            label .later:
                hide eileen
                with dissolve
            return
    """.trimIndent() + "\n"

    fun testSampleParsesClean() {
        val file = parse(sample)
        assertEquals(emptyList<String>(), errors(file))
    }

    fun testDeclarations() {
        assertEquals(
            listOf(
                "DEFINE:e*", "DEFAULT:points", "IMAGE:eileen", "IMAGE:bg", "TRANSFORM:slide", "STYLE:big",
                "SCREEN:hud", "PYTHON:score", "PYTHON:helper", "PYTHON:Thing", "PYTHON:mystore.other",
                "LABEL:start", "LABEL:chooser", "LABEL:_call_1",
                // `menu chooser:` sets the global label (renpy/parser.py menu_statement); `call … from` does not.
                "LABEL:chooser.later",
            ),
            decls(parse(sample)),
        )
    }

    fun testReferences() {
        assertEquals(
            listOf(
                "STYLE:default", "SCREEN:stats", "IMAGE:bg room", "TRANSITION:fade", "IMAGE:eileen happy",
                "TRANSFORM:slide", "TRANSFORM:left", "CHARACTER:e", "CHARACTER:e", "LABEL:.later",
                "SCREEN:hud", "LABEL:other_label", "IMAGE:eileen", "TRANSITION:dissolve",
            ),
            refs(parse(sample)),
        )
    }

    fun testIndentationErrors() {
        val file = parse("label a:\n    x\n      y\n    if z:\nlabel b:\nlabel c:\n    return\n")
        assertEquals(listOf("Unexpected indentation at line 3", "Expected an indented block at line 4"), errors(file))
    }

    fun testIncompleteCodeStillBuildsTree() {
        // Typing in progress must not throw or swallow the rest of the file.
        val file = parse("label a:\n    jump \n    show\n    call screen\n    e \"x\n    \"\nlabel b:\n    return\n")
        assertTrue(decls(file).contains("LABEL:b"))
    }

    /** Every .rpy in the SDK (engine, launcher, tutorial, The Question) parses without errors. */
    fun testSdkCorpus() {
        val home = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) } ?: return
        val failures = mutableListOf<String>()
        var count = 0
        Files.walk(home).use { paths ->
            paths.filter { it.extension == "rpy" || it.extension == "rpym" }.forEach { path ->
                count++
                val errs = errors(parse(path.readText()))
                if (errs.isNotEmpty()) failures += "${home.relativize(path)}: ${errs.take(3)}"
            }
        }
        assertTrue("no scripts found", count > 500)
        assertEquals("$count files, ${failures.size} with errors:\n" + failures.joinToString("\n"), 0, failures.size)
    }
}
