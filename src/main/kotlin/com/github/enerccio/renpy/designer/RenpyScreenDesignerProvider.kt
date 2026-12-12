package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import java.io.IOException
import java.nio.file.Path

/**
 * A game script that defines screens opens in a text editor with a "Design" view beside it (the
 * editor alone at first; the editor's toolbar switches). Other scripts open as before.
 */
class RenpyScreenDesignerProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean {
        if (file.fileType != RenpyFileType || !file.isInLocalFileSystem || file.extension != "rpy") return false
        if (RenpyDecompiledScripts.getInstance(project).isDecompiled(file)) return false
        if (RenpyProjectUtil.gameBaseFor(file) == null) return false
        val text = FileDocumentManager.getInstance().getCachedDocument(file)?.charsSequence ?: try {
            VfsUtilCore.loadText(file)
        } catch (_: IOException) {
            return false
        }
        return RenpyScreenDesigner.definesScreens(text)
    }

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        val text = TextEditorProvider.getInstance().createEditor(project, file) as TextEditor
        val base = RenpyProjectUtil.gameBaseFor(file)!!.let { Path.of(it.path) }
        val designer = RenpyScreenDesigner(project, file, text, base)
        return TextEditorWithPreview(text, designer, "Ren'Py Screen", TextEditorWithPreview.Layout.SHOW_EDITOR)
    }

    override fun getEditorTypeId(): String = "renpy-screen-designer"
    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** A game's scripts, images or fonts changed on disk: its preview process loads the game again. */
class RenpyScreenPreviewFilesListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        val preview = project.getServiceIfCreated(RenpyScreenPreview::class.java) ?: return
        for (e in events) {
            val path = e.path
            if (path.contains("/renpy-support/") || path.contains("/game/cache/") || path.contains("/game/saves/")) continue
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext in WATCHED) preview.fileChanged(path)
        }
    }

    companion object {
        private val WATCHED = setOf("rpy", "rpym", "py", "png", "jpg", "jpeg", "webp", "avif", "svg", "ttf", "otf", "ttc", "rpa")
    }
}
