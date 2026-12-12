package com.github.enerccio.renpy

import com.github.enerccio.renpy.debug.RenpyPositionConverter
import com.github.enerccio.renpy.debug.RenpyStdlibSources
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkLayout
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerUtil
import java.nio.file.Files
import java.nio.file.Path

/**
 * Standard library sources are kept only where they compile to the SDK's own modules, and the
 * debugger maps the game's `lib/python3.X/…` frames to them. Needs `RENPY_SDK_HOME`; with
 * `RENPY_CPYTHON_TGZ` (CPython's source tarball of the SDK's Python) the real library is checked too.
 */
class RenpyStdlibSourcesTest : BasePlatformTestCase() {
    private val sdkHome: Path? = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) }
    private lateinit var tmp: Path

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("renpy-stdlib")
        VfsRootAccess.allowRootAccess(testRootDisposable, tmp.toRealPath().toString(), tmp.toString(), RenpyStdlibSources.dir.toString())
    }

    override fun tearDown() {
        try {
            tmp.toFile().walk().forEach { it.setWritable(true) }
            tmp.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun run(vararg args: String): String {
        val out = CapturingProcessHandler(GeneralCommandLine(*args)).runProcess(120_000)
        assertEquals(out.stderr, 0, out.exitCode)
        return out.stdout.trim()
    }

    fun testOnlyModulesThatCompileToTheSdksAreKeptAndFramesMapToThem() {
        val home = sdkHome ?: return
        val python = RenpySdkLayout.python(home).toString()
        val version = run(python, "-I", "-c", "import sys; print('%d.%d.%d' % sys.version_info[:3])")

        // A fake SDK whose library has three compiled modules.
        val fakeHome = tmp.resolve("fake-sdk")
        val lib = fakeHome.resolve("lib/python3.12")
        val sources = tmp.resolve("sources")
        Files.createDirectories(sources.resolve("pkg"))
        val good = "def f(x):\n    y = x + 1\n    return y\n"
        Files.writeString(sources.resolve("good.py"), good)
        Files.writeString(sources.resolve("pkg/__init__.py"), "A = 1\n")
        Files.writeString(sources.resolve("changed.py"), "# patched\ndef g():\n    return 2\n")
        Files.writeString(sources.resolve("third.py"), "B = 2\n")
        for (rel in listOf("good.py", "pkg/__init__.py", "changed.py", "third.py")) {
            Files.createDirectories(lib.resolve(rel).parent)
            run(python, "-I", "-c", "import py_compile, sys; py_compile.compile(sys.argv[1], cfile=sys.argv[2], dfile=sys.argv[3], doraise=True)",
                sources.resolve(rel).toString(), lib.resolve(rel + "c").toString(), "lib/python3.12/$rel")
        }

        // CPython's tarball: the same good module, an unpatched `changed`, a module the SDK lacks.
        val tree = tmp.resolve("tree/Python-$version/Lib")
        Files.createDirectories(tree.resolve("pkg"))
        Files.writeString(tree.resolve("good.py"), good)
        Files.writeString(tree.resolve("pkg/__init__.py"), "A = 1\n")
        Files.writeString(tree.resolve("changed.py"), "def g():\n    return 2\n")
        Files.writeString(tree.resolve("extra.py"), "C = 3\n")
        val tgz = tmp.resolve("Python-$version.tgz")
        run(python, "-I", "-c", "import tarfile, sys; t = tarfile.open(sys.argv[1], 'w:gz'); t.add(sys.argv[2], arcname=sys.argv[3]); t.close()",
            tgz.toString(), tmp.resolve("tree/Python-$version").toString(), "Python-$version")

        val mirror = RenpyStdlibSources.mirror(fakeHome)
        try {
            val manifest = RenpyStdlibSources.extract(Path.of(python), tgz, lib, mirror.resolve("lib/python3.12"))!!
            assertEquals(version, manifest.python)
            assertEquals(2, manifest.kept)
            assertEquals(listOf("changed.py"), manifest.different)
            assertEquals(1, manifest.missing)
            val kept = mirror.resolve("lib/python3.12/good.py")
            assertEquals(good, Files.readString(kept))
            assertFalse("read-only", Files.isWritable(kept))
            assertTrue(Files.isRegularFile(mirror.resolve("lib/python3.12/pkg/__init__.py")))
            assertFalse(Files.exists(mirror.resolve("lib/python3.12/changed.py")))
            assertFalse(Files.exists(mirror.resolve("lib/python3.12/extra.py")))
            assertEquals(mirror, RenpyStdlibSources.ready(fakeHome))

            // pydevd names the frame after the game's folder; it maps to the source and back.
            val base = tmp.resolve("game-base")
            Files.createDirectories(base)
            val converter = RenpyPositionConverter(base, fakeHome)
            val shown = converter.convertFromPython(converter.pythonPosition("$base/lib/python3.12/good.py", 2), "f")!!
            assertEquals(kept.toRealPath().toString(), Path.of(shown.file.path).toRealPath().toString())
            assertEquals(1, shown.line)
            assertEquals("CPython $version", RenpyStdlibSources.describe(shown.file))
            assertTrue(RenpyStdlibSources.isSource(shown.file))
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mirror.resolve("lib/python3.12/good.py"))!!
            val back = converter.convertToPython(XDebuggerUtil.getInstance().createPosition(vf, 2)!!)
            assertEquals("$base/lib/python3.12/good.py", back.file)
            assertEquals(3, back.line)

            // A module left out stays unmapped.
            assertNull(converter.convertFromPython(converter.pythonPosition("$base/lib/python3.12/changed.py", 2), "g"))
        } finally {
            mirror.toFile().walk().forEach { it.setWritable(true) }
            mirror.toFile().deleteRecursively()
        }
    }

    fun testTheSdksStandardLibraryMatchesCPython() {
        val home = sdkHome ?: return
        val tgz = System.getenv("RENPY_CPYTHON_TGZ")?.let { Path.of(it) } ?: return
        val sdk = RenpySdk("test", home.toString(), "test", managed = false)
        val out = tmp.resolve("mirror/lib/python3.12")
        val manifest = RenpyStdlibSources.extract(sdk.python, tgz, home.resolve("lib/python3.12"), out)!!
        assertTrue("kept ${manifest.kept}", manifest.kept >= 400)
        assertTrue(Files.isRegularFile(out.resolve("json/__init__.py")))
        assertTrue(Files.isRegularFile(out.resolve("collections/__init__.py")))
        println("standard library: ${manifest.kept} kept, left out ${manifest.different}, ${manifest.missing} without source")
    }
}
