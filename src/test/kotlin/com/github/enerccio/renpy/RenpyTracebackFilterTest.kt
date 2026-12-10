package com.github.enerccio.renpy

import com.github.enerccio.renpy.run.RenpyTracebackFilter
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

class RenpyTracebackFilterTest : BasePlatformTestCase() {
    private lateinit var base: Path
    private lateinit var sdk: Path

    override fun setUp() {
        super.setUp()
        base = Files.createTempDirectory("game-base")
        sdk = Files.createTempDirectory("renpy-sdk")
        Files.createDirectories(base.resolve("game"))
        Files.writeString(base.resolve("game/script.rpy"), "label start:\n    return\n")
        Files.createDirectories(sdk.resolve("renpy/common"))
        Files.writeString(sdk.resolve("renpy/common/00start.rpy"), "# common\n")
    }

    override fun tearDown() {
        try {
            base.toFile().deleteRecursively()
            sdk.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun links(line: String): List<String> {
        val result = RenpyTracebackFilter(project, base, sdk).applyFilter(line, line.length) ?: return emptyList()
        return result.resultItems.map { line.substring(it.highlightStartOffset, it.highlightEndOffset) }
    }

    fun testTracebackLines() {
        assertEquals(listOf("game/script.rpy\", line 2"), links("  File \"game/script.rpy\", line 2, in script"))
        assertEquals(listOf("renpy/common/00start.rpy\", line 1"), links("  File \"renpy/common/00start.rpy\", line 1, in script call"))
    }

    fun testLintStyleLines() {
        assertEquals(listOf("game/script.rpy:2"), links("game/script.rpy:2 The label foo is not defined."))
    }

    fun testUnknownFilesAreNotLinked() {
        assertEquals(emptyList<String>(), links("  File \"game/missing.rpy\", line 3, in script"))
        assertEquals(emptyList<String>(), links("nothing to see here"))
    }

    fun testPathResolution() {
        val f = RenpyTracebackFilter(project, base, sdk)
        assertEquals(base.resolve("game/script.rpy"), f.resolve("game/script.rpy"))
        assertEquals(sdk.resolve("renpy/common/00start.rpy"), f.resolve("renpy/common/00start.rpy"))
    }
}
