package com.github.enerccio.renpy.sdk

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.system.CpuArch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/** A registered Ren'Py SDK. [managed] SDKs were downloaded by the plugin and may be deleted by it. */
data class RenpySdk(
    val name: String,
    val homePath: String,
    val version: String,
    val managed: Boolean,
) {
    val home: Path get() = Path.of(homePath)

    /** The platform binary that `renpy.sh` / `renpy.exe` would start. */
    val launcher: Path get() = RenpySdkLayout.launcher(home)

    /** The bundled Python interpreter (3.12 in Ren'Py 8.6). */
    val python: Path get() = RenpySdkLayout.python(home)

    val isValid: Boolean get() = RenpySdkLayout.isSdkHome(home) && Files.isRegularFile(launcher)
}

/**
 * Layout of an extracted SDK, checked against 8.6.2:
 * `renpy.py`, `renpy/`, `lib/py3-<platform>/{renpy,python}[.exe]`, `lib/python3.12/` (stdlib, .pyc only).
 */
object RenpySdkLayout {
    fun platformDir(): String = when {
        SystemInfo.isMac -> "py3-mac-universal"
        SystemInfo.isWindows -> "py3-windows-x86_64"
        CpuArch.isArm64() -> "py3-linux-aarch64"
        else -> "py3-linux-x86_64"
    }

    private fun exe(name: String) = if (SystemInfo.isWindows) "$name.exe" else name

    fun launcher(home: Path): Path = home.resolve("lib").resolve(platformDir()).resolve(exe("renpy"))
    fun python(home: Path): Path = home.resolve("lib").resolve(platformDir()).resolve(exe("python"))

    fun isSdkHome(home: Path): Boolean =
        home.resolve("renpy.py").isRegularFile() && home.resolve("renpy").isDirectory()

    private val VERSION = Regex("""^version\s*=\s*['"]([^'"]+)['"]""", RegexOption.MULTILINE)

    /** Reads the full version from `renpy/vc_version.py`, e.g. `8.6.2.26112614`. */
    fun readFullVersion(home: Path): String? {
        val f = home.resolve("renpy").resolve("vc_version.py")
        if (!f.isRegularFile()) return null
        return VERSION.find(Files.readString(f))?.groupValues?.get(1)
    }

    /** Short display version: `8.6.2.26112614` → `8.6.2`. */
    fun shortVersion(full: String): String = full.split('.').take(3).joinToString(".")
}
