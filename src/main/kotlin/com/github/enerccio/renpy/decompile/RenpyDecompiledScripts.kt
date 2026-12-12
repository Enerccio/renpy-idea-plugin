package com.github.enerccio.renpy.decompile

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.AdditionalLibraryRootsListener
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Ren'Py scripts the project's games have only in compiled form (`.rpyc`/`.rpymc` with no `.rpy`,
 * or inside `.rpa` archives), decompiled by `renpy_decompile.py` with the project SDK's Python into
 * the IDE's system folder. They are indexed as a library, open read-only, and the debugger shows
 * them where the game runs the compiled script: every statement keeps its original line.
 */
@Service(Service.Level.PROJECT)
class RenpyDecompiledScripts(private val project: Project, private val scope: CoroutineScope) {
    /** A decompiled script: where it is, and the file names the running game gives it. */
    class Script(val key: String, val file: Path, val runtime: Path, val original: Path?, val fromSource: Boolean)

    class Game(val base: Path, val src: Path, val scripts: List<Script>, val failed: Map<String, String>)

    @Volatile
    var games: List<Game> = emptyList()
        private set

    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        @OptIn(FlowPreview::class)
        scope.launch {
            requests.debounce(DEBOUNCE_MS).collect {
                try {
                    update()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LOG.warn("Could not decompile the game's compiled scripts", e)
                }
            }
        }
    }

    /** Decompiles what changed, soon; calls close together run once. */
    fun refresh() {
        requests.tryEmit(Unit)
    }

    /** The folders holding decompiled scripts, for the library and the index scope. */
    fun roots(): List<VirtualFile> =
        games.mapNotNull { LocalFileSystem.getInstance().findFileByNioFile(it.src) }

    /** The decompiled script the game reports as [path] (absolute), if there is one. */
    fun decompiledFor(path: String): Path? {
        val key = norm(path)
        for (game in games) for (script in game.scripts) {
            if (norm(script.runtime) == key || (script.original != null && norm(script.original) == key)) return script.file
        }
        return null
    }

    /**
     * The path the game knows a decompiled script by: the name its code was compiled with (Python
     * frames use that), which is also its statements' name unless the file was moved.
     */
    fun runtimePathFor(file: Path): Path? {
        val key = norm(file)
        for (game in games) for (script in game.scripts) {
            if (norm(script.file) == key) return script.original ?: script.runtime
        }
        return null
    }

    fun scriptFor(file: VirtualFile): Script? {
        val key = norm(file.path)
        return games.asSequence().flatMap { it.scripts }.firstOrNull { norm(it.file) == key }
    }

    fun isDecompiled(file: VirtualFile): Boolean {
        val path = norm(file.path)
        return games.any { path.startsWith(norm(it.src) + "/") }
    }

    /** The decompiled script for a compiled file of the game (`game/script.rpyc`). */
    fun decompiledForCompiled(file: VirtualFile): Path? {
        val base = RenpyProjectUtil.gameBaseFor(file) ?: return null
        val rel = VfsUtilCore.getRelativePath(file, base) ?: return null
        val game = games.firstOrNull { norm(it.base) == norm(base.path) } ?: return null
        return game.scripts.firstOrNull { it.key == rel }?.file
    }

    /** Decompiles now and waits; [refresh] is the usual way. */
    suspend fun update() {
        val sdk = RenpyProjectSettings.getInstance(project).sdk
        val bases = readAction {
            (listOfNotNull(RenpyProjectUtil.gameBase(project)) + RenpyProjectUtil.detectGameBases(project))
                .distinct().mapNotNull { it.fileSystem.getNioPath(it) }
        }
        val result = if (sdk == null || !sdk.isValid) emptyList() else withBackgroundProgress(project, "Decompiling Ren'Py scripts") {
            withContext(Dispatchers.IO) {
                val script = ensureScript()
                bases.mapNotNull { base -> decompile(sdk.python, sdk.home, script, base) }
            }
        }
        val oldRoots = roots()
        games = result
        val newRoots = withContext(Dispatchers.IO) {
            result.mapNotNull { game ->
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(game.src)?.also {
                    VfsUtil.markDirtyAndRefresh(false, true, true, it)
                }
            }
        }
        for (game in result) {
            LOG.info("Decompiled scripts of ${game.base}: ${game.scripts.size}, failed: ${game.failed.size}")
            for ((key, error) in game.failed) LOG.warn("Could not decompile $key: $error")
        }
        if (oldRoots != newRoots) {
            withContext(Dispatchers.EDT) {
                WriteAction.run<RuntimeException> {
                    AdditionalLibraryRootsListener.fireAdditionalLibraryChanged(project, LIBRARY_NAME, oldRoots, newRoots, LIBRARY_NAME)
                }
            }
        }
    }

    private fun decompile(python: Path, sdkHome: Path, script: Path, base: Path): Game? {
        val out = cacheDir(base)
        val cmd = GeneralCommandLine(python.toString(), "-I", script.toString(), sdkHome.toString(), "--game", base.toString(), out.toString())
            .withCharset(StandardCharsets.UTF_8)
            .withWorkDirectory(sdkHome.toFile())
        val output = CapturingProcessHandler(cmd).runProcess(TIMEOUT_MS)
        if (output.exitCode != 0 || output.isTimeout) {
            LOG.warn("Decompiling ${base}'s scripts failed (exit ${output.exitCode}): ${output.stderr.takeLast(2000)}")
        }
        val manifest = out.resolve("manifest.json")
        if (!Files.isRegularFile(manifest)) return null
        val data = try {
            Gson().fromJson(Files.readString(manifest), Manifest::class.java)
        } catch (e: JsonSyntaxException) {
            LOG.warn("Unreadable $manifest", e)
            return null
        } ?: return null
        val src = out.resolve("src")
        val scripts = mutableListOf<Script>()
        val failed = linkedMapOf<String, String>()
        for ((key, entry) in data.entries.orEmpty()) {
            if (entry.ok != true || entry.out == null || entry.runtime == null) {
                failed[key] = entry.error ?: "unknown error"
                continue
            }
            scripts += Script(
                key = key,
                file = src.resolve(entry.out).normalize(),
                runtime = base.resolve(entry.runtime).normalize(),
                original = entry.original?.let { base.resolve(it).normalize() },
                fromSource = entry.from_source == true,
            )
        }
        return Game(base, src, scripts, failed)
    }

    @Suppress("PropertyName")
    private class Manifest(val entries: Map<String, Entry>?)

    @Suppress("PropertyName")
    private class Entry(
        val ok: Boolean?, val out: String?, val runtime: String?, val original: String?,
        val error: String?, val from_source: Boolean?,
    )

    companion object {
        const val LIBRARY_NAME = "Ren'Py decompiled scripts"
        private const val DEBOUNCE_MS = 1500L
        private const val TIMEOUT_MS = 10 * 60 * 1000
        private val LOG = logger<RenpyDecompiledScripts>()

        fun getInstance(project: Project): RenpyDecompiledScripts = project.service()

        private val supportDir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support")

        /** Each game's decompiled scripts go to a folder of their own. */
        fun cacheDir(base: Path): Path {
            val name = base.fileName?.toString()?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "game"
            val id = Integer.toHexString(norm(base).hashCode())
            return supportDir.resolve("decompiled").resolve("$name-$id")
        }

        /** Writes the decompiler from the plugin's resources if it is missing or out of date. */
        @Throws(IOException::class)
        fun ensureScript(): Path {
            val bytes = RenpyDecompiledScripts::class.java.getResourceAsStream("/renpy/decompiler/renpy_decompile.py")
                ?.use { it.readBytes() } ?: throw IOException("missing resource renpy_decompile.py")
            val target = supportDir.resolve("decompiler").resolve("renpy_decompile.py")
            if (!(Files.exists(target) && Files.readAllBytes(target).contentEquals(bytes))) {
                Files.createDirectories(target.parent)
                Files.write(target, bytes)
            }
            return target
        }

        private fun norm(path: Path): String = norm(path.toString())

        private fun norm(path: String): String {
            val p = FileUtil.toSystemIndependentName(Path.of(path).normalize().toString()).removeSuffix("/")
            return if (SystemInfo.isFileSystemCaseSensitive) p else p.lowercase()
        }
    }
}
