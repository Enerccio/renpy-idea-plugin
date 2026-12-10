package com.github.enerccio.renpy.sdk

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * A folder holding a stand-in `_multiprocessing` module, added to the Python SDK made from a
 * Ren'Py SDK's bundled interpreter.
 *
 * Ren'Py's Python ships without `_multiprocessing` (and `unittest`), and PyCharm's skeleton
 * generator needs both, so it fails on that interpreter and PyCharm reports an IDE error. The
 * generator puts the SDK's roots on its `sys.path`, which is how it finds this module (Ren'Py's
 * Python ignores `PYTHONPATH`). The module only switches multiprocessing to "fork" and registers
 * a minimal `unittest` in the generator's own process; see the module's docstring.
 */
object RenpyGeneratorShim {
    private const val MODULE = "_multiprocessing.py"
    private const val RESOURCE = "/renpy/generator-shim/$MODULE"

    val dir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support", "generator-shim")

    private fun resourceBytes(): ByteArray = javaClass.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
        ?: throw IOException("missing resource $RESOURCE")

    /** Whether the shim on disk matches this plugin version's. Cheap: no VFS access. */
    fun isCurrent(): Boolean = try {
        val target = dir.resolve(MODULE)
        Files.exists(target) && Files.readAllBytes(target).contentEquals(resourceBytes())
    } catch (e: IOException) {
        false
    }

    /** Writes (or refreshes) the shim and returns its folder, or null if it cannot be written. Not on the EDT. */
    fun ensure(): VirtualFile? = try {
        val bytes = resourceBytes()
        val target = dir.resolve(MODULE)
        if (!Files.exists(target) || !Files.readAllBytes(target).contentEquals(bytes)) {
            Files.createDirectories(dir)
            Files.write(target, bytes)
        }
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)
    } catch (e: IOException) {
        logger<RenpyGeneratorShim>().warn("Could not write the skeleton generator shim", e)
        null
    }
}
