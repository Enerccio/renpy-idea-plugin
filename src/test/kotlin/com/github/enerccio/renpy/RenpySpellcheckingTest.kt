package com.github.enerccio.renpy

import com.github.enerccio.renpy.editor.RenpyTextTokenizer
import com.intellij.grazie.spellcheck.GrazieSpellCheckingInspection
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpySpellcheckingTest : BasePlatformTestCase() {
    fun testOnlyWhatThePlayerReadsIsChecked() {
        myFixture.enableInspections(GrazieSpellCheckingInspection())
        myFixture.configureByText(
            "script.rpy",
            """
            define e = Character("Eileen", color="#c8ffc8")
            image bg qwzxroom = "qwzxroom.png"
            # A <TYPO descr="Typo: In word 'mispelled'">mispelled</TYPO> comment.
            label qwzx_start:
                scene bg qwzxroom
                e "This is <TYPO descr="Typo: In word 'mispelled'">mispelled</TYPO>, {b}bold{/b} and [qwzxvar] {w=0.5}fine." (what_color="#qwzxff")
                "Qwzxname" "Said by a string <TYPO descr="Typo: In word 'speakr'">speakr</TYPO>."
                menu:
                    "A <TYPO descr="Typo: In word 'chioce'">chioce</TYPO>":
                        # Python lines follow PyCharm's own rules for Python.
                        ${'$'} chosen = "left"
                        jump qwzx_start
            """.trimIndent() + "\n",
        )
        myFixture.checkHighlighting(false, false, false)
    }

    fun testTagsInterpolationsAndEscapesAreLeftOut() {
        val literal = "\"Hi {b}there{/b} [player_name]\\n{{literal}} [[too]] {w=0.5}end\""
        assertEquals(
            listOf("Hi ", "there", " ", "", "literal}} ", "too]] ", "end").filter { it.isNotEmpty() },
            RenpyTextTokenizer.textRanges(literal).map { it.substring(literal) },
        )
    }
}
