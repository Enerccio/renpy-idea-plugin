package com.github.enerccio.renpy

import com.github.enerccio.renpy.newproject.RenpyNewProjectSettings
import com.github.enerccio.renpy.newproject.RenpyProjectGenerator
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkLayout
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

class RenpyNewProjectTest : BasePlatformTestCase() {
    /** Creates a game with the SDK's launcher, into a folder the IDE has already made (with .idea). */
    fun testGeneratesGameFromSdkTemplate() {
        val home = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) } ?: return
        val sdk = RenpySdk("Ren'Py test", home.toString(), RenpySdkLayout.readFullVersion(home) ?: "", false)
        val target = Files.createTempDirectory("renpy-new").resolve("My Game")
        Files.createDirectories(target.resolve(".idea"))
        try {
            RenpyProjectGenerator.generate(sdk, target, RenpyNewProjectSettings(sdk, 1280, 720, "#66cc00", light = true))
            val game = target.resolve("game")
            for (f in listOf("script.rpy", "options.rpy", "gui.rpy", "screens.rpy", "gui/main_menu.png")) {
                assertTrue(f, Files.exists(game.resolve(f)))
            }
            val gui = game.resolve("gui.rpy").readText()
            assertTrue(gui.contains("gui.init(1280, 720)"))
            assertTrue(gui.contains("define gui.accent_color = '#66cc00'"))
            assertTrue(game.resolve("options.rpy").readText().contains("define config.name = _(\"My Game\")"))
        } finally {
            target.parent.toFile().deleteRecursively()
        }
    }
}
