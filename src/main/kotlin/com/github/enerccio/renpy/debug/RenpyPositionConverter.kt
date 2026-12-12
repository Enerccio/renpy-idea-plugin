package com.github.enerccio.renpy.debug

import com.intellij.xdebugger.XSourcePosition
import com.jetbrains.python.debugger.PyLocalPositionConverter
import com.jetbrains.python.debugger.PySourcePosition
import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Ren'Py names the SDK's own scripts `renpy/common/…` relative to the SDK, but pydevd makes every
 * relative file name absolute against the working directory, which is the game's base folder. So
 * `<base>/renpy/…` frames that do not exist there are mapped to `<sdk>/renpy/…`, and back.
 *
 * Scripts the game has only compiled are shown in their decompiled copies, whose lines are the
 * original lines: `<base>/game/x.rpy` that does not exist maps to the copy, and back.
 *
 * The standard library is compiled with names like `lib/python3.12/json/__init__.py`, so its frames
 * are `<base>/lib/python3.12/…` too; once [RenpyStdlibSources] has the SDK's sources, they map to
 * those (`<mirror>/lib/python3.12/…`), and back.
 */
class RenpyPositionConverter(
    private val base: Path,
    private val sdkHome: Path?,
    private val decompiled: RenpyDecompiledScripts? = null,
) : PyLocalPositionConverter() {
    private val gameRenpy = base.resolve("renpy").toString() + "/"
    private val sdkRenpy = sdkHome?.resolve("renpy")?.toString()?.plus("/")
    private val gameLib = base.resolve("lib").toString() + "/"
    private val sdkLib = sdkHome?.resolve("lib")?.toString()?.plus("/")

    override fun convertFromPython(position: PySourcePosition, frameName: String?): XSourcePosition? {
        val file = position.file
        if (sdkRenpy != null && file.startsWith(gameRenpy) && !Files.exists(Path.of(file))) {
            return super.convertFromPython(create(sdkRenpy + file.removePrefix(gameRenpy), position.line), frameName)
        }
        stdlibSource(file)?.let { return super.convertFromPython(create(it.toString(), position.line), frameName) }
        if (decompiled != null && !exists(file)) {
            val copy = decompiled.decompiledFor(file)
            if (copy != null) return super.convertFromPython(create(copy.toString(), position.line), frameName)
        }
        return super.convertFromPython(position, frameName)
    }

    override fun convertToPython(position: XSourcePosition): PySourcePosition {
        val converted = super.convertToPython(position)
        if (sdkRenpy != null && converted.file.startsWith(sdkRenpy)) {
            return create(gameRenpy + converted.file.removePrefix(sdkRenpy), converted.line)
        }
        val mirror = sdkHome?.let { RenpyStdlibSources.ready(it) }
        if (mirror != null && converted.file.startsWith(mirror.toString() + "/")) {
            return create(base.toString() + converted.file.removePrefix(mirror.toString()), converted.line)
        }
        if (decompiled != null) {
            val runtime = decompiled.runtimePathFor(Path.of(converted.file))
            if (runtime != null) return create(runtime.toString(), converted.line)
        }
        return converted
    }

    /** A position as pydevd reports one: an absolute file name and a 1-based line. */
    fun pythonPosition(file: String, line: Int): PySourcePosition = create(file, line)

    /** The downloaded source of a standard library module the game runs from `lib/python3.X/` compiled only. */
    private fun stdlibSource(file: String): Path? {
        val rel = when {
            file.startsWith(gameLib) -> file.removePrefix(gameLib)
            sdkLib != null && file.startsWith(sdkLib) -> file.removePrefix(sdkLib)
            else -> return null
        }
        if (!rel.startsWith("python") || exists(file)) return null
        val mirror = sdkHome?.let { RenpyStdlibSources.ready(it) } ?: return null
        return mirror.resolve("lib").resolve(rel).takeIf { Files.isRegularFile(it) }
    }

    private fun exists(file: String): Boolean = try {
        Files.exists(Path.of(file))
    } catch (_: InvalidPathException) {
        false
    }
}
