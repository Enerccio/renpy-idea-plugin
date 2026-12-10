package com.github.enerccio.renpy.resolve

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager

/**
 * Images Ren'Py defines automatically from files in `game/images/` (8.6 `_scan_images_directory`):
 * the file name, lowercased, without extension and `@` oversampling suffix; folders are ignored.
 * `images/sylvie blue smile.png` → `sylvie blue smile`.
 */
object RenpyImages {
    val EXTENSIONS = listOf("jpg", "jpeg", "png", "webp", "avif", "svg")

    data class ImageFile(val name: String, val file: VirtualFile) {
        val tag: String get() = name.substringBefore(' ')
        val attributes: List<String> get() = name.split(' ').drop(1).filter { it.isNotEmpty() }
    }

    fun imageName(file: VirtualFile): String = file.nameWithoutExtension.lowercase().substringBefore('@').trim()

    fun isInImagesDir(file: VirtualFile): Boolean {
        var dir = file.parent
        while (dir != null) {
            if (dir.name == "images" && dir.parent?.name == "game") return true
            dir = dir.parent
        }
        return false
    }

    /** All automatic images in the project, by tag. */
    fun byTag(project: Project): Map<String, List<ImageFile>> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val scope = GlobalSearchScope.projectScope(project)
        val result = EXTENSIONS.asSequence()
            .flatMap { FilenameIndex.getAllFilesByExt(project, it, scope).asSequence() }
            .filter { isInImagesDir(it) }
            .map { ImageFile(imageName(it), it) }
            .filter { it.name.isNotEmpty() }
            .groupBy { it.tag }
        CachedValueProvider.Result.create(result, VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS)
    }
}
