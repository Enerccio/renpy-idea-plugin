package com.github.enerccio.renpy.project

import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

object RenpyProjectUtil {
    /** A game base is a directory with a `game/` folder that holds `.rpy` or `.rpyc` files. */
    fun isGameBase(dir: VirtualFile): Boolean {
        val game = dir.findChild("game") ?: return false
        if (!game.isDirectory) return false
        var found = false
        VfsUtilCore.iterateChildrenRecursively(game, { it.isDirectory || !found }) { f ->
            if (!f.isDirectory && f.extension in SCRIPT_EXTENSIONS) found = true
            !found
        }
        return found
    }

    /** The project dir itself, or its direct subfolders, that are game bases. */
    fun detectGameBases(project: Project): List<VirtualFile> {
        val root = project.guessProjectDir() ?: return emptyList()
        if (isGameBase(root)) return listOf(root)
        return root.children.filter { it.isDirectory && !it.name.startsWith(".") && isGameBase(it) }
    }

    /** The configured game base, or the first detected one. */
    fun gameBase(project: Project): VirtualFile? {
        val configured = RenpyProjectSettings.getInstance(project).gameBase
        if (configured != null) {
            val root = project.guessProjectDir()?.let { it.fileSystem.getNioPath(it) }
            val path = root?.resolve(configured) ?: Path.of(configured)
            return LocalFileSystem.getInstance().findFileByNioFile(path)
        }
        return detectGameBases(project).firstOrNull()
    }

    /** The game base that contains [file], found by walking up to a folder with `game/`. */
    fun gameBaseFor(file: VirtualFile): VirtualFile? {
        var dir: VirtualFile? = if (file.isDirectory) file else file.parent
        while (dir != null) {
            val game = dir.findChild("game")
            if (game != null && game.isDirectory && (VfsUtilCore.isAncestor(game, file, false) || dir == file)) return dir
            dir = dir.parent
        }
        return null
    }

    val SCRIPT_EXTENSIONS = setOf("rpy", "rpyc", "rpym", "rpymc")

    /** Folders inside a game base that should not be indexed. */
    val EXCLUDED_DIRS = listOf("game/cache", "game/saves", "game/tl/None")
}
