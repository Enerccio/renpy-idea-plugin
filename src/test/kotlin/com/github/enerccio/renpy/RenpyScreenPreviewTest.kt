package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyScreenDesignerProvider
import com.github.enerccio.renpy.designer.RenpyScreenPreview
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/**
 * The screen designer's preview process, against a real Ren'Py SDK and a copy of its The Question.
 * Skipped unless RENPY_SDK_HOME points at one.
 */
class RenpyScreenPreviewTest : BasePlatformTestCase() {
    private val sdkHome: Path? = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) }
    private var sdk: RenpySdk? = null
    private lateinit var base: Path

    override fun setUp() {
        super.setUp()
        base = Files.createTempDirectory("renpy-preview").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, base.toString())
        if (sdkHome != null) {
            VfsRootAccess.allowRootAccess(testRootDisposable, sdkHome.toRealPath().toString(), sdkHome.toString())
            sdk = RenpySdkRegistry.getInstance().add(sdkHome, managed = false)
        }
    }

    override fun tearDown() {
        try {
            RenpyScreenPreview.getInstance(project).stopAll()
            sdk?.let {
                RenpyPythonSdkBridge.remove(it)
                RenpySdkRegistry.getInstance().remove(it.name)
            }
            RenpyProjectSettings.getInstance(project).sdkName = null
            base.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    /** Tests run on the EDT; the preview's IO runs on a pooled thread meanwhile. */
    private fun <T> blocking(block: suspend () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread<T> { runBlocking { block() } }
        return PlatformTestUtil.waitForFuture(future, 5 * 60 * 1000)
    }

    private fun copyTheQuestion(sdk: RenpySdk) {
        sdk.home.resolve("the_question").toFile().copyRecursively(base.toFile())
        base.resolve("game").toFile().walk().filter { it.name.endsWith(".rpyc") || it.name == "cache" }.forEach { it.deleteRecursively() }
    }

    private fun lineOf(text: String, needle: String): Int = text.lines().indexOfFirst { it.contains(needle) } + 1

    fun testScreensRenderWithTheLinesThatMadeTheirWidgets() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        val screensRpy = Files.readString(base.resolve("game/screens.rpy"))

        val screens = blocking { preview.screens(base) }
        val say = screens.single { it.name == "say" }
        assertEquals("game/screens.rpy", say.file)
        assertEquals(lineOf(screensRpy, "screen say(who, what):"), say.line)
        assertEquals(listOf("who" to false, "what" to false), say.parameters)
        assertTrue(screens.any { it.name == "main_menu" })

        // The main menu as Ren'Py draws it: the navigation's Start button has its line.
        val menu = blocking { preview.render(base, "main_menu", "", null, null) }
        assertTrue(menu.toString(), menu is RenpyScreenPreview.Rendered)
        menu as RenpyScreenPreview.Rendered
        assertEquals(1280, menu.width)
        assertEquals(720, menu.height)
        assertTrue(menu.image.width >= 1280)
        val start = lineOf(screensRpy, "textbutton _(\"Start\")")
        val startBox = menu.boxes.single { it.file == "game/screens.rpy" && it.line == start }
        assertTrue(startBox.toString(), startBox.x > 0 && startBox.y > 0 && startBox.width > 10 && startBox.height > 10)
        // Something is drawn there (the background is an opaque image).
        val scale = menu.image.width / 1280.0
        assertEquals(255, menu.image.getRGB((10 * scale).toInt(), (10 * scale).toInt()) ushr 24)

        // The structure: `use navigation` holds navigation's statements, with their properties' lines.
        val tree = menu.tree!!
        assertEquals("screen", tree.kind)
        val use = tree.walk().single { it.kind == "use" && it.label == "use navigation" }
        val startNode = use.walk().single { it.line == start }
        assertEquals("textbutton", startNode.kind)
        assertEquals(listOf(RenpyScreenPreview.Property("action", "Start()", start)), startNode.properties)
        assertTrue(tree.walk().any { it.kind == "else" })
        val accepted = blocking { preview.properties(base, "textbutton") }
        assertTrue(accepted.toString(), "action" in accepted && "xalign" in accepted && accepted.none { it.startsWith("hover_") })

        // `say` needs `who` and `what`: samples are used and reported.
        val sayResult = blocking { preview.render(base, "say", "", null, null) } as RenpyScreenPreview.Rendered
        assertTrue(sayResult.samples, sayResult.samples.contains("who=\"Eileen\"") && sayResult.samples.contains("what="))
        // The dialogue is placed by the default character's `what` style, as in the game.
        val what = sayResult.boxes.single { it.line == lineOf(screensRpy, "text what id \"what\"") }
        assertTrue(what.toString(), what.x > 100)
        val given = blocking { preview.render(base, "say", "who=None, what='Hi'", null, null) } as RenpyScreenPreview.Rendered
        assertEquals("", given.samples)

        // Text that is not saved: a new line in `say` is drawn, with its line.
        val edited = screensRpy.replace("        text what id \"what\"\n", "        text what id \"what\"\n        text \"Preview probe\"\n")
        assertFalse(edited == screensRpy)
        val probeLine = lineOf(edited, "Preview probe")
        val probe = blocking { preview.render(base, "say", "", "game/screens.rpy", edited) } as RenpyScreenPreview.Rendered
        assertTrue(probe.boxes.toString(), probe.boxes.any { it.line == probeLine && it.kind == "Text" })

        // A parse error names its line; an error while the screen runs, the screen's line.
        val broken = blocking { preview.render(base, "say", "", "game/screens.rpy", edited.replace("screen say(who, what):", "screen say(who, what:")) }
        assertTrue(broken.toString(), broken is RenpyScreenPreview.Failed && broken.line == say.line)
        val failing = edited.replace("        text \"Preview probe\"\n", "        text \"[1/0]\"\n")
        val raised = blocking { preview.render(base, "say", "", "game/screens.rpy", failing) }
        assertTrue(raised.toString(), raised is RenpyScreenPreview.Failed && raised.message.contains("ZeroDivisionError"))

        // Nothing of the preview's is left in the game's folder.
        assertFalse(Files.exists(base.resolve("log.txt")))
        assertFalse(Files.exists(base.resolve("traceback.txt")))
    }

    fun testAChangedFileRestartsThePreview() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        val first = blocking { preview.screens(base) }
        assertFalse(first.any { it.name == "zz_added" })
        var notified = 0
        preview.addListener(testRootDisposable) { notified++ }

        // A new screen in another file, on disk: the next request loads the game again.
        Files.writeString(base.resolve("game/zz_added.rpy"), "screen zz_added():\n    text \"Added\"\n")
        preview.fileChanged(base.resolve("game/zz_added.rpy").toString())
        assertEquals(1, notified)
        val again = blocking { preview.screens(base) }
        assertTrue(again.any { it.name == "zz_added" && it.file == "game/zz_added.rpy" })
    }

    fun testOnlyScriptsThatDefineScreensGetTheDesigner() {
        val sdk = sdk ?: return
        copyTheQuestion(sdk)
        val fs = LocalFileSystem.getInstance()
        val provider = RenpyScreenDesignerProvider()
        assertTrue(provider.accept(project, fs.refreshAndFindFileByNioFile(base.resolve("game/screens.rpy"))!!))
        assertFalse(provider.accept(project, fs.refreshAndFindFileByNioFile(base.resolve("game/script.rpy"))!!))
        assertFalse(provider.accept(project, fs.refreshAndFindFileByNioFile(base.resolve("game/gui.rpy"))!!))
    }
}
