package com.github.enerccio.renpy

import com.github.enerccio.renpy.designer.RenpyScreenDesignerProvider
import com.github.enerccio.renpy.designer.RenpyScreenPreview
import com.github.enerccio.renpy.designer.RenpyScenePlan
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

    private fun pixels(r: RenpyScreenPreview.Result): IntArray {
        val image = (r as RenpyScreenPreview.Rendered).image
        return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    }

    fun testDevicesAndLanguages() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        val screensRpy = Files.readString(base.resolve("game/screens.rpy"))
        val touchHeader = screensRpy.lines().indexOfFirst { it.trim() == "variant \"touch\"" }  // 0-based: the line after `screen quick_menu():`

        // The desktop: Ren'Py's own variants, the quick menu that is not the touch one.
        val desktopResult = blocking { preview.render(base, "quick_menu", "", null, null) }
        val desktop = desktopResult as? RenpyScreenPreview.Rendered ?: return fail(desktopResult.toString())
        assertEquals(listOf("large", "pc"), desktop.variants)
        assertTrue(desktop.boxes.none { it.line > touchHeader })
        assertTrue(desktop.languages.toString(), "french" in desktop.languages && "japanese" in desktop.languages)

        // A phone: the touch quick menu, from its lines.
        val phoneResult = blocking { preview.render(base, "quick_menu", "", null, null, RenpyScreenPreview.Device.PHONE) }
        val phone = phoneResult as? RenpyScreenPreview.Rendered ?: return fail(phoneResult.toString())
        assertEquals(listOf("small", "phone", "touch", "android", "mobile"), phone.variants)
        assertTrue(phone.boxes.toString(), phone.boxes.any { it.line > touchHeader && it.kind == "MultiBox" })

        // French, and back: the main menu's words change, then are as they were.
        val english = pixels(blocking { preview.render(base, "main_menu", "", null, null) })
        val french = blocking { preview.render(base, "main_menu", "", null, null, language = "french") }
        assertTrue(french.toString(), french is RenpyScreenPreview.Rendered)
        assertFalse(english.contentEquals(pixels(french)))
        assertTrue(english.contentEquals(pixels(blocking { preview.render(base, "main_menu", "", null, null) })))
        assertFalse(Files.exists(base.resolve("traceback.txt")))
        // The language picked is the preview's own: none of the game's data is saved, so the
        // game does not start in French next time.
        preview.stopAll()
        Files.createDirectories(base.resolve("game/saves"))
        Files.deleteIfExists(base.resolve("game/saves/persistent"))
        blocking { preview.render(base, "main_menu", "", null, null, language = "french") }
        preview.stopAll()
        Thread.sleep(2000)
        assertFalse(Files.exists(base.resolve("game/saves/persistent")))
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

    /** The scene a script sets up: images where Ren'Py puts them, each with the statement that showed it. */
    fun testScene() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        fun st(line: Int, text: String) = RenpyScreenPreview.SceneStatement("game/script.rpy", line, text)
        fun sprites(vararg statements: RenpyScreenPreview.SceneStatement): RenpyScreenPreview.SceneRendered {
            val r = blocking { preview.scene(base, statements.toList()) }
            return r as? RenpyScreenPreview.SceneRendered ?: throw AssertionError(r.toString())
        }

        val plain = sprites(st(26, "scene bg uni"), st(31, "show sylvie green normal"))
        assertEquals(listOf("bg:0", "sylvie:1"), plain.sprites.map { it.tag + ":" + it.statement })
        val sylvie = plain.sprites[1]
        // Ren'Py's default placement: centred, standing on the bottom of the screen.
        assertEquals(640.0, sylvie.posX, 1.0)
        assertEquals(720.0, sylvie.posY, 1.0)
        assertEquals(720.0, sylvie.y + sylvie.height, 1.0)
        assertEquals(640.0, sylvie.x + sylvie.width / 2, 1.0)

        // A position written into the statement's block (what dragging writes) moves it, over `at`.
        val moved = RenpyScenePlan.withPosition("show sylvie green normal at right", "", "0.25", "1.0")
        val placed = sprites(st(26, "scene bg uni"), st(31, moved))
        assertEquals(320.0, placed.sprites[1].posX, 1.0)
        assertEquals(1.0, placed.sprites[1].posY / 720.0, 0.01)

        // Showing the tag again makes the later statement its owner; hiding removes it.
        assertEquals(2, sprites(st(26, "scene bg uni"), st(31, "show sylvie green normal"), st(55, "show sylvie green smile")).sprites[1].statement)
        assertEquals(listOf("bg"), sprites(st(26, "scene bg uni"), st(31, "show sylvie green normal"), st(40, "hide sylvie")).sprites.map { it.tag })

        // A broken statement is reported at its line.
        val broken = blocking { preview.scene(base, listOf(st(26, "scene bg uni"), st(31, "show sylvie at"))) }
        assertTrue(broken.toString(), broken is RenpyScreenPreview.Failed && broken.line == 31)
        assertFalse(Files.exists(base.resolve("traceback.txt")))
    }

    /** A layered image defined as the editor has it, under a camera; the zoom and turn a block gives an image. */
    fun testSceneLayeredImagesAndCamera() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        fun st(line: Int, text: String) = RenpyScreenPreview.SceneStatement("game/script.rpy", line, text)
        val layered = st(200, """
            layeredimage ide_li:
                always:
                    Solid("#ff0000", xysize=(200, 400))
                group face:
                    attribute happy default:
                        Solid("#00ff00", xysize=(100, 100))
                    attribute sad:
                        Solid("#0000ff", xysize=(100, 100))
        """.trimIndent())
        fun scene(vararg statements: RenpyScreenPreview.SceneStatement): RenpyScreenPreview.SceneRendered {
            val r = blocking { preview.scene(base, statements.toList(), definitions = listOf(layered)) }
            return r as? RenpyScreenPreview.SceneRendered ?: throw AssertionError(r.toString())
        }
        fun rgb(r: RenpyScreenPreview.SceneRendered, x: Double, y: Double): Int {
            val k = r.image.width.toDouble() / r.width
            val px = (x * k).toInt()
            val py = (y * k).toInt()
            if (px !in 0 until r.image.width || py !in 0 until r.image.height) return -1
            return r.image.getRGB(px, py) and 0xFFFFFF
        }

        // Its default attribute, then another: the parts of the layered image, where Ren'Py puts it.
        val plain = scene(st(26, "scene black"), st(31, "show ide_li"))
        val li = plain.sprites.single { it.tag == "ide_li" }
        assertEquals(listOf(540.0, 320.0, 200.0, 400.0), listOf(li.x, li.y, li.width, li.height))
        assertEquals(0x00FF00, rgb(plain, 590.0, 370.0))
        assertEquals(0xFF0000, rgb(plain, 600.0, 600.0))
        assertEquals(0x0000FF, rgb(scene(st(26, "scene black"), st(31, "show ide_li sad")), 590.0, 370.0))
        assertEquals(listOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), li.matrix)

        // A camera zooms and moves the layer: the box and the matrix follow what is drawn.
        for (camera in listOf("camera:\n    zoom 1.5", "camera:\n    zoom 0.5 xoffset 100", "camera:\n    rotate 90")) {
            val r = scene(st(20, camera), st(26, "scene black"), st(31, "show ide_li sad"))
            val s = r.sprites.single { it.tag == "ide_li" }
            // The face (blue) is the top-left quarter of the image's box... turned with the layer.
            val (fx, fy) = s.toScreen(540.0 + 50.0, 320.0 + 50.0)
            assertEquals(camera, 0x0000FF, rgb(r, fx, fy))
            val (bx, by) = s.toScreen(540.0 + 50.0, 320.0 + 150.0)
            assertEquals(camera, 0xFF0000, rgb(r, bx, by))
            val (cx, cy) = s.toScreen(640.0, 520.0)
            assertEquals(camera, s.x + s.width / 2, cx, 1.0)
            assertEquals(camera, s.y + s.height / 2, cy, 1.0)
        }
        val zoomed = scene(st(20, "camera:\n    zoom 2.0"), st(26, "scene black"), st(31, "show ide_li sad")).sprites.single { it.tag == "ide_li" }
        assertEquals(listOf(1080.0, 640.0, 400.0, 800.0), listOf(zoomed.x, zoomed.y, zoomed.width, zoomed.height))
        // A move on the screen is half as far in the layer.
        assertEquals(50.0 to 25.0, zoomed.toLayerDelta(100.0, 50.0))

        // The zoom and turn the statement's block gives (not the `at` list's).
        val turned = scene(st(26, "scene black"), st(31, "show ide_li sad:\n    zoom 1.5\n    rotate 30")).sprites.single { it.tag == "ide_li" }
        assertEquals(1.5, turned.zoom, 0.001)
        assertEquals(30.0, turned.rotate, 0.001)
        assertEquals(1.0, li.zoom, 0.001)
        assertEquals(0.0, li.rotate, 0.001)
        // What the handles write is what Ren'Py then shows.
        val written = RenpyScenePlan.withZoom(RenpyScenePlan.withRotate("show ide_li sad:\n    zoom 1.5\n    rotate 30", "", 45.0), "", 2.0)
        val again = scene(st(26, "scene black"), st(31, written)).sprites.single { it.tag == "ide_li" }
        assertEquals(2.0, again.zoom, 0.001)
        assertEquals(45.0, again.rotate, 0.001)

        // The ATL window plays it too, from the same definition: an attribute as `show` picks it.
        val frames = blocking { preview.atl(base, "li", listOf(layered), listOf(st(1, "scene ide_atl_background"), st(2, "show ide_li sad")), 0.0, 5, 20, 320) }
        assertTrue(frames.toString(), frames is RenpyScreenPreview.AtlFrames && frames.done && frames.frames.size == 1)
        val f = (frames as RenpyScreenPreview.AtlFrames).frames[0]
        // (Blue, give or take the scaling's rounding.)
        val face = f.getRGB((590 * 320 / 1280), (370 * 320 / 1280))
        assertTrue(Integer.toHexString(face), (face shr 16 and 0xFF) < 8 && (face shr 8 and 0xFF) < 8 && (face and 0xFF) > 247)

        // A broken definition is reported at its line.
        val broken = blocking {
            preview.scene(base, listOf(st(26, "scene black")), definitions = listOf(st(200, "layeredimage ide_li:\n    attribute")))
        }
        assertTrue(broken.toString(), broken is RenpyScreenPreview.Failed && broken.line == 200)
    }

    /** ATL over time: frames until nothing moves, a request going on from the last, a `repeat` that never ends. */
    fun testAtlFrames() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        fun st(line: Int, text: String) = RenpyScreenPreview.SceneStatement("game/script.rpy", line, text)
        fun frames(key: String, defs: List<RenpyScreenPreview.SceneStatement>, sts: List<RenpyScreenPreview.SceneStatement>, start: Double, count: Int): RenpyScreenPreview.AtlFrames {
            val r = blocking { preview.atl(base, key, defs, sts, start, count, 20, 320) }
            return r as? RenpyScreenPreview.AtlFrames ?: throw AssertionError(r.toString())
        }
        fun same(a: java.awt.image.BufferedImage, b: java.awt.image.BufferedImage): Boolean =
            a.width == b.width && a.height == b.height && (0 until a.height).all { y -> (0 until a.width).all { x -> a.getRGB(x, y) == b.getRGB(x, y) } }

        val slide = listOf(st(26, "scene bg uni"), st(31, "show sylvie green normal:\n    xalign 0.0\n    linear 1.0 xalign 1.0"))
        val all = frames("slide", emptyList(), slide, 0.0, 60)
        // It moves for a second, then stands still: 21 frames at 20 a second.
        assertTrue(all.done)
        assertEquals(1.0, all.end!!, 0.051)
        assertEquals(21, all.frames.size)
        assertEquals(320, all.frames[0].width)
        assertEquals(180, all.frames[0].height)
        assertFalse(same(all.frames[0], all.frames[10]))
        // It ends as the block's last state shown still.
        val right = frames("right", emptyList(), listOf(st(26, "scene bg uni"), st(31, "show sylvie green normal:\n    xalign 1.0")), 0.0, 5)
        assertTrue(right.done)
        assertEquals(1, right.frames.size)
        assertTrue(same(right.frames[0], all.frames.last()))

        // Asked in two parts, the second goes on from the first.
        val first = frames("parts", emptyList(), slide, 0.0, 5)
        assertFalse(first.done)
        val second = frames("parts", emptyList(), slide, 0.25, 5)
        assertTrue(same(second.frames[0], all.frames[5]))
        assertTrue(same(second.frames[4], all.frames[9]))

        // A transform (as the editor has it) on the sample image: `repeat` never ends.
        val bounce = st(3, "transform ide_test_bounce:\n    yoffset 0\n    easein 0.5 yoffset -100\n    easeout 0.5 yoffset 0\n    repeat")
        val sample = listOf(RenpyScreenPreview.SceneStatement("<ide>", 1, "scene ide_atl_background"),
            RenpyScreenPreview.SceneStatement("<ide>", 1, "show ide_atl_sample at ide_test_bounce"))
        val bounced = frames("bounce", listOf(bounce), sample, 0.0, 30)
        assertFalse(bounced.done)
        assertEquals(30, bounced.frames.size)
        assertFalse(same(bounced.frames[0], bounced.frames[10]))
        assertTrue(same(bounced.frames[0], bounced.frames[20]))

        // A broken transform is reported at its line.
        val broken = blocking { preview.atl(base, "broken", listOf(st(7, "transform ide_test_broken:\n    xpos (0.5")), sample, 0.0, 5, 20, 320) }
        assertTrue(broken.toString(), broken is RenpyScreenPreview.Failed && broken.line == 7)
        assertFalse(Files.exists(base.resolve("traceback.txt")))
    }


    /** A transition plays from the old scene to the new for its delay, then stands still. */
    fun testAtlTransition() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        copyTheQuestion(sdk)
        val preview = RenpyScreenPreview.getInstance(project)
        fun st(line: Int, text: String) = RenpyScreenPreview.SceneStatement("game/script.rpy", line, text)
        val statements = listOf(st(26, "scene bg uni"), st(31, "show sylvie green normal"), st(32, "with dissolve"))
        val r = blocking { preview.atl(base, "dissolve", emptyList(), statements, 0.0, 40, 20, 320, transition = "dissolve", old = 1) }
        val frames = r as? RenpyScreenPreview.AtlFrames ?: throw AssertionError(r.toString())
        // `dissolve` takes half a second.
        assertTrue(frames.done)
        assertEquals(0.5, frames.end!!, 0.051)
        fun pixel(i: Int) = frames.frames[i].getRGB(160, 90)
        // The middle of the screen: the background, then Sylvie through it, then Sylvie.
        val old = blocking { preview.atl(base, "old", emptyList(), statements.take(1), 0.0, 1, 20, 320) } as RenpyScreenPreview.AtlFrames
        val new = blocking { preview.atl(base, "new", emptyList(), statements, 0.0, 1, 20, 320) } as RenpyScreenPreview.AtlFrames
        assertEquals(old.frames[0].getRGB(160, 90), pixel(0))
        assertEquals(new.frames[0].getRGB(160, 90), pixel(frames.frames.size - 1))
        assertTrue(pixel(5) != pixel(0) && pixel(5) != pixel(frames.frames.size - 1))

        val wrong = blocking { preview.atl(base, "wrong", emptyList(), statements, 0.0, 5, 20, 320, transition = "no_such_transition", old = 1) }
        assertTrue(wrong.toString(), wrong is RenpyScreenPreview.Failed && wrong.line == 32 && wrong.message.contains("NameError"))
    }
}
