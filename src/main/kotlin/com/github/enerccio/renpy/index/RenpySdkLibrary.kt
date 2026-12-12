package com.github.enerccio.renpy.index

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.AdditionalLibraryRootsListener
import com.intellij.openapi.roots.AdditionalLibraryRootsProvider
import com.intellij.openapi.roots.SyntheticLibrary
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import javax.swing.Icon

/**
 * The project SDK's `renpy/common`: the engine's own script (built-in transforms, transitions,
 * characters, screens' support labels). It is indexed as a library so that names like `left`,
 * `dissolve` and `narrator` resolve whether or not the SDK's Python is the project interpreter.
 * Only `renpy/common` is added, not the launcher or the sample games next to it.
 */
object RenpySdkCommon {
    fun dir(project: Project): VirtualFile? {
        val sdk = RenpyProjectSettings.getInstance(project).sdk ?: return null
        return LocalFileSystem.getInstance().findFileByNioFile(sdk.home.resolve("renpy").resolve("common"))
    }

    /**
     * Call after the project's SDK changes so the library is re-indexed. The new SDK's directory
     * may not be in the VFS yet, so it is looked up off the EDT; the change is fired on the EDT.
     */
    fun fireChanged(project: Project, oldDir: VirtualFile?) {
        ReadAction.nonBlocking<VirtualFile?> { dir(project) }
            .expireWith(project)
            .finishOnUiThread(ModalityState.nonModal()) { newDir ->
                if (oldDir == newDir) return@finishOnUiThread
                WriteAction.run<RuntimeException> {
                    AdditionalLibraryRootsListener.fireAdditionalLibraryChanged(
                        project, LIBRARY_NAME, listOfNotNull(oldDir), listOfNotNull(newDir), LIBRARY_NAME,
                    )
                }
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    const val LIBRARY_NAME = "Ren'Py SDK"
}

class RenpySdkLibraryProvider : AdditionalLibraryRootsProvider() {
    override fun getAdditionalProjectLibraries(project: Project): Collection<SyntheticLibrary> {
        val decompiled = RenpyDecompiledScripts.getInstance(project).roots()
        val dir = RenpySdkCommon.dir(project)
        return listOfNotNull(dir?.let { RenpySdkLibrary(it) }, decompiled.takeIf { it.isNotEmpty() }?.let { RenpyDecompiledLibrary(it) })
    }

    override fun getRootsToWatch(project: Project): Collection<VirtualFile> =
        listOfNotNull(RenpySdkCommon.dir(project)) + RenpyDecompiledScripts.getInstance(project).roots()
}

/** Scripts the game has only compiled, decompiled (see [RenpyDecompiledScripts]). */
private class RenpyDecompiledLibrary(private val roots: List<VirtualFile>) : SyntheticLibrary(), ItemPresentation {
    override fun getSourceRoots(): Collection<VirtualFile> = roots
    override fun equals(other: Any?): Boolean = other is RenpyDecompiledLibrary && other.roots == roots
    override fun hashCode(): Int = roots.hashCode()
    override fun getPresentableText(): String = RenpyDecompiledScripts.LIBRARY_NAME
    override fun getLocationString(): String? = null
    override fun getIcon(unused: Boolean): Icon = RenpyIcons.RENPY
}

private class RenpySdkLibrary(private val dir: VirtualFile) : SyntheticLibrary(), ItemPresentation {
    override fun getSourceRoots(): Collection<VirtualFile> = listOf(dir)
    override fun equals(other: Any?): Boolean = other is RenpySdkLibrary && other.dir == dir
    override fun hashCode(): Int = dir.hashCode()
    override fun getPresentableText(): String = RenpySdkCommon.LIBRARY_NAME + " (renpy/common)"
    override fun getLocationString(): String = dir.presentableUrl
    override fun getIcon(unused: Boolean): Icon = RenpyIcons.RENPY
}
