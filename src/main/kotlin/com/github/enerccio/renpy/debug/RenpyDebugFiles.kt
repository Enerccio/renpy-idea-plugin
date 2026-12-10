package com.github.enerccio.renpy.debug

import com.intellij.openapi.application.PathManager
import com.jetbrains.python.PythonHelper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The files a game started for debugging loads, written from the plugin's resources into the
 * IDE's system folder (never into the game):
 *  - `hook/0000_ide_debug.rpy`: on the game's search path through `RENPY_SEARCHPATH`;
 *  - `helpers/renpy_ide_debug.py`: the game side of the debugger;
 *  - `stdlib/`: `bdb` and `xmlrpc`, which pydevd needs and Ren'Py's Python leaves out.
 */
object RenpyDebugFiles {
    private val FILES = listOf(
        "hook/0000_ide_debug.rpy",
        "helpers/renpy_ide_debug.py",
        "stdlib/bdb.py",
        "stdlib/xmlrpc/__init__.py",
        "stdlib/xmlrpc/client.py",
        "stdlib/xmlrpc/server.py",
        "stdlib/LICENSE-PSF.txt",
        "stdlib/README.txt",
    )

    val dir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support", "debug")
    val hookDir: Path get() = dir.resolve("hook")
    val helpersDir: Path get() = dir.resolve("helpers")
    val stdlibDir: Path get() = dir.resolve("stdlib")

    /** Writes any file that is missing or differs from this plugin version's. */
    @Throws(IOException::class)
    fun ensure() {
        for (name in FILES) {
            val bytes = javaClass.getResourceAsStream("/renpy/debug/$name")?.use { it.readBytes() }
                ?: throw IOException("missing resource /renpy/debug/$name")
            val target = dir.resolve(name)
            if (Files.exists(target) && Files.readAllBytes(target).contentEquals(bytes)) continue
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
            if (name.endsWith(".rpy")) {
                // A stale compiled hook would win over the new source only if newer; drop it anyway.
                Files.deleteIfExists(dir.resolve(name + "c"))
            }
        }
    }

    /**
     * The environment that makes a game connect to the IDE on [port]: `RENPY_SEARCHPATH` loads the
     * hook, `RENPY_IDE_DEBUG` configures it. [attach] marks a game started outside the IDE.
     */
    fun environment(port: Int, attach: Boolean): Map<String, String> {
        val paths = listOf(helpersDir.toString(), PythonHelper.DEBUGGER.pythonPathEntry, stdlibDir.toString())
        val config = """{"host": "127.0.0.1", "port": $port, "suspend": false, "attach": $attach, """ +
            """"paths": [${paths.joinToString(", ") { json(it) }}]}"""
        return linkedMapOf("RENPY_SEARCHPATH" to hookDir.toString(), "RENPY_IDE_DEBUG" to config)
    }

    private fun json(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
