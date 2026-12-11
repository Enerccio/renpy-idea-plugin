package com.github.enerccio.renpy.assets

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.resolve.RenpyImages
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope

/** An image the game can show: declared with `image`, or a file of `game/images` (an automatic image). */
class RenpyImageAsset(
    val name: String,
    /** The `image` statement's file and offset; null for an automatic image. */
    val declarationFile: VirtualFile?,
    val declarationOffset: Int,
    /** The picture to preview: the automatic image's file, or the file a declaration names. */
    val file: VirtualFile?,
    /** Where it comes from, for display: `script.rpy:12` or `images/bg room.png`. */
    val where: String,
) {
    val tag: String get() = name.substringBefore(' ')
    val isDeclared: Boolean get() = declarationFile != null
}

/** A sound file of the game, with the `audio.` name Ren'Py gives it when it is in `game/audio`. */
class RenpyAudioAsset(
    val file: VirtualFile,
    /** Its path from `game/`, as `play music "audio/theme.ogg"` names it. */
    val path: String,
    /** `theme` for `audio.theme` (so `play music theme`), or null outside the audio directory. */
    val audioName: String?,
)

/** The game's images and sounds, as Ren'Py finds them. Read action. */
object RenpyAssets {
    /** `renpy/common/00audio.rpy`: the extensions `_scan_audio_directory` takes. */
    val AUDIO_EXTENSIONS = listOf("wav", "mp2", "mp3", "ogg", "opus", "flac")

    private val IMAGE_FILE = Regex("""["']([^"'\n]+\.(?:${RenpyImages.EXTENSIONS.joinToString("|")}))["']""", RegexOption.IGNORE_CASE)

    fun images(project: Project): List<RenpyImageAsset> {
        val scope = RenpyIndex.gameScope(project)
        val result = ArrayList<RenpyImageAsset>()
        for (tag in RenpyIndex.allKeys(RenpyIndexKeys.IMAGES, project, scope)) {
            for (decl in RenpyIndex.find(RenpyIndexKeys.IMAGES, tag, project, scope)) {
                val name = decl.name ?: continue
                val vf = decl.containingFile?.virtualFile ?: continue
                val line = decl.containingFile.viewProvider.document?.getLineNumber(decl.textRange.startOffset)?.plus(1)
                val picture = IMAGE_FILE.find(decl.text)?.groupValues?.get(1)?.let { pictureFile(vf, it) }
                result += RenpyImageAsset(name, vf, decl.textRange.startOffset, picture, "${relative(vf)}${line?.let { ":$it" } ?: ""}")
            }
        }
        for (image in RenpyImages.byTag(project).values.flatten()) {
            result += RenpyImageAsset(image.name, null, 0, image.file, relative(image.file))
        }
        return result.sortedWith(compareBy<RenpyImageAsset> { it.name }.thenBy { !it.isDeclared })
    }

    fun audio(project: Project): List<RenpyAudioAsset> {
        val scope = GlobalSearchScope.projectScope(project)
        val files = AUDIO_EXTENSIONS.flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .mapNotNull { f -> gameDir(f)?.let { game -> f to VfsUtilCore.getRelativePath(f, game, '/') } }
            .filter { it.second != null }
            .sortedBy { it.second }
        // `audio.__dict__.setdefault(base, fn)`: the first file with a name keeps it.
        val taken = HashSet<String>()
        return files.map { (file, path) ->
            val name = if (path!!.startsWith("audio/")) file.nameWithoutExtension.lowercase().takeIf { taken.add(it) } else null
            RenpyAudioAsset(file, path, name)
        }
    }

    /** What `play music` or `show` would be written with for these names. */
    fun audioReference(asset: RenpyAudioAsset): String =
        asset.audioName?.takeIf { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) } ?: "\"${asset.path}\""

    /** The `game` directory holding [file], if any. */
    private fun gameDir(file: VirtualFile): VirtualFile? {
        var dir = file.parent
        while (dir != null) {
            if (dir.name == "game" && dir.parent != null && RenpyProjectUtil.gameBaseFor(dir.parent) == dir.parent) return dir
            dir = dir.parent
        }
        return null
    }

    private fun relative(file: VirtualFile): String {
        val game = gameDir(file) ?: return file.name
        return VfsUtilCore.getRelativePath(file, game, '/') ?: file.name
    }

    /** Ren'Py looks for a file named in a script under `game/` and then `game/images/`. */
    private fun pictureFile(script: VirtualFile, name: String): VirtualFile? {
        val game = gameDir(script) ?: return null
        return game.findFileByRelativePath(name) ?: game.findChild("images")?.findFileByRelativePath(name)
    }
}
