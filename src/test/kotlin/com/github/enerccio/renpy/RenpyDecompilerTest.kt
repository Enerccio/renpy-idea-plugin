package com.github.enerccio.renpy

import com.github.enerccio.renpy.debug.RenpyPositionConverter
import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.python.debugger.PySourcePosition
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/**
 * The `.rpyc` decompiler, against a real Ren'Py SDK. Skipped unless RENPY_SDK_HOME points at one.
 */
class RenpyDecompilerTest : BasePlatformTestCase() {
    private val sdkHome: Path? = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) }
    private var sdk: RenpySdk? = null

    override fun setUp() {
        super.setUp()
        if (sdkHome != null) {
            VfsRootAccess.allowRootAccess(testRootDisposable, sdkHome.toRealPath().toString(), sdkHome.toString())
            sdk = RenpySdkRegistry.getInstance().add(sdkHome, managed = false)
        }
    }

    override fun tearDown() {
        try {
            sdk?.let {
                RenpyPythonSdkBridge.remove(it)
                RenpySdkRegistry.getInstance().remove(it.name)
            }
            RenpyProjectSettings.getInstance(project).sdkName = null
        } finally {
            super.tearDown()
        }
    }

    /** Tests run on the EDT, which the update needs: it runs on a pooled thread meanwhile. */
    private fun update(decompiled: RenpyDecompiledScripts) {
        val done = com.intellij.openapi.application.ApplicationManager.getApplication()
            .executeOnPooledThread { runBlocking { decompiled.update() } }
        com.intellij.testFramework.PlatformTestUtil.waitForFuture(done, 5 * 60 * 1000)
    }

    private fun resource(name: String): Path {
        val url = javaClass.getResource(name) ?: error("missing $name")
        return Path.of(url.toURI())
    }

    /**
     * Every compiled script of the SDK (engine, launcher, tutorial, The Question, their
     * translations) decompiles into text that Ren'Py's own parser reads back into the same
     * statements, each on its original line.
     */
    fun testEveryCompiledScriptOfTheSdkRoundTrips() {
        val sdk = sdk ?: return
        val out = Files.createTempDirectory("renpy-decompile")
        try {
            val files = Files.walk(sdk.home).use { s ->
                s.filter { it.toString().endsWith(".rpyc") || it.toString().endsWith(".rpymc") }.map { it.toString() }.sorted().toList()
            }
            val decompiler = RenpyDecompiledScripts.ensureScript()
            val cmd = GeneralCommandLine(listOf(sdk.python.toString(), "-I", resource("/renpy/decompiler_roundtrip.py").toString(),
                sdk.home.toString(), decompiler.toString(), out.toString()) + files)
            val output = ExecUtil.execAndGetOutput(cmd, 10 * 60 * 1000)
            val results = output.stdout.lines().filter { it.startsWith("{") }.map { JsonParser.parseString(it).asJsonObject }
            assertEquals(output.stderr.takeLast(3000), files.size, results.size)
            val problems = mutableListOf<String>()
            var exact = 0
            for (r in results) {
                val rel = sdk.home.relativize(Path.of(r["rpyc"].asString)).invariantSeparatorsPathString
                val ok = r["ok"]?.asBoolean == true
                val sameLines = r["same_lines"]?.asBoolean == true
                if (ok && sameLines) exact++
                val known = KNOWN.entries.firstOrNull { (pattern, _) -> Regex(pattern).matches(rel) }
                if (known != null) continue
                if (!ok || !sameLines) problems += "$rel: ${r["difference"]?.asString}"
            }
            assertTrue(problems.joinToString("\n"), problems.isEmpty())
            assertTrue("exact: $exact of ${results.size}", exact >= results.size - 12)
        } finally {
            out.toFile().deleteRecursively()
        }
    }

    /**
     * A game whose scripts are compiled only, loose and in an archive: they are decompiled into a
     * library the index sees, and the debugger maps the game's file names to the copies and back.
     */
    fun testGameWithoutSourcesIsDecompiledIntoTheLibrary() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val base = Files.createTempDirectory("renpy-nosource")
        val decompiled = RenpyDecompiledScripts.getInstance(project)
        try {
            val game = base.resolve("game")
            Files.createDirectories(game)
            val question = sdk.home.resolve("the_question/game")
            for (f in listOf("script.rpyc", "gui.rpyc", "options.rpyc")) Files.copy(question.resolve(f), game.resolve(f))
            // screens.rpyc in an archive, the way Ren'Py's archiver writes one.
            val archive = """
                import pickle, sys, zlib
                game, src = sys.argv[1], sys.argv[2]
                key = 0x42a1
                data = open(src + "/screens.rpyc", "rb").read()
                with open(game + "/scripts.rpa", "wb") as f:
                    f.write(b"RPA-3.0 %016x %08x\n" % (0, 0))
                    offset = f.tell()
                    f.write(data)
                    index = {"screens.rpyc": [(offset ^ key, len(data) ^ key, b"")]}
                    at = f.tell()
                    f.write(zlib.compress(pickle.dumps(index, 2)))
                    f.seek(0)
                    f.write(b"RPA-3.0 %016x %08x\n" % (at, key))
            """.trimIndent()
            val made = ExecUtil.execAndGetOutput(GeneralCommandLine(sdk.python.toString(), "-I", "-c", archive, game.toString(), question.toString()), 60_000)
            assertEquals(made.stderr, 0, made.exitCode)

            // The game is the project's: its content root.
            val baseVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
            VfsRootAccess.allowRootAccess(testRootDisposable, base.toRealPath().toString(), base.toString())
            RenpyProjectSettings.getInstance(project).gameBase = base.toString()
            assertNotNull(baseVf)

            update(decompiled)
            val scripts = decompiled.games.flatMap { it.scripts }
            assertEquals(scripts.map { it.key }.toString(), setOf("game/script.rpyc", "game/gui.rpyc", "game/options.rpyc", "game/scripts.rpa:screens.rpyc"),
                scripts.map { it.key }.toSet())

            // Each copy has every statement on its original line.
            val copy = decompiled.decompiledFor(base.resolve("game/script.rpy").toString())!!
            val lines = Files.readAllLines(copy)
            val original = Files.readAllLines(question.resolve("script.rpy"))
            for ((i, line) in original.withIndex()) {
                val t = line.trim()
                if (t.startsWith("label ") || t.startsWith("jump ") || t.startsWith("menu")) assertEquals("line ${i + 1}", t, lines[i].trim())
            }
            assertFalse(Files.isWritable(copy))

            // The index sees the decompiled labels and screens.
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            com.intellij.openapi.application.runReadAction {
                assertTrue(RenpyIndex.find(RenpyIndexKeys.LABELS, "rightaway", project).isNotEmpty())
                assertTrue(RenpyIndex.find(RenpyIndexKeys.SCREENS, "main_menu", project).isNotEmpty())
            }

            // The debugger: the game's name for a script is shown in the copy, and back.
            val converter = RenpyPositionConverter(base, sdk.home, decompiled)
            val frame = com.intellij.openapi.application.runReadAction<com.intellij.xdebugger.XSourcePosition?> {
                converter.convertFromPython(converter.pythonPosition(base.resolve("game/script.rpy").toString(), 20), null)
            }
            assertEquals(copy.invariantSeparatorsPathString, Path.of(frame!!.file.path).invariantSeparatorsPathString)
            val back = com.intellij.openapi.application.runReadAction<PySourcePosition> { converter.convertToPython(frame) }
            assertEquals(base.resolve("game/script.rpy").invariantSeparatorsPathString, Path.of(back.file).invariantSeparatorsPathString)
            assertEquals(20, back.line)
        } finally {
            RenpyProjectSettings.getInstance(project).gameBase = null
            update(decompiled)
            base.toFile().deleteRecursively()
        }
    }

    companion object {
        /** Compiled scripts the round trip cannot check, and why. */
        private val KNOWN = mapOf(
            // `testcase`/`testsuite` statements, for Ren'Py's test runner, are not decompiled.
            ".*/testcases\\.rpyc" to "testcase statements",
            // Made by Ren'Py 6, whose compiled format differs in ways the parser cannot reproduce.
            "renpy/common/_layout/.*" to "Ren'Py 6 files",
            "renpy/common/_compat/.*" to "Ren'Py 6 files",
            // Uses an `icon` screen statement that its own init code registers.
            "renpy/common/00iconbutton\\.rpyc" to "custom screen statement",
            // A `use` whose arguments span lines: they come back on one line.
            "launcher/game/distribute_gui\\.rpyc" to "argument lines",
        )
    }
}
