package com.github.enerccio.renpy.decompile

import com.github.enerccio.renpy.lang.RenpyCompiledFileType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.nio.file.Files
import java.util.function.Function
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/** Says, above a decompiled script or a standard library source, where it comes from and that it is read-only. */
class RenpyDecompiledNotificationProvider : EditorNotificationProvider, DumbAware {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        if (com.github.enerccio.renpy.debug.RenpyStdlibSources.isSource(file)) {
            val from = com.github.enerccio.renpy.debug.RenpyStdlibSources.describe(file) ?: "CPython"
            val text = "Standard library source from $from, checked to compile to the module the Ren'Py SDK runs. Read-only."
            return Function { editor -> EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).text(text) }
        }
        val scripts = RenpyDecompiledScripts.getInstance(project)
        if (!scripts.isDecompiled(file)) return null
        val script = scripts.scriptFor(file) ?: return null
        val from = script.key.replace(":", " → ")
        val text = if (script.fromSource) {
            "The source of $from, taken from the archive. Read-only: the game runs the compiled script."
        } else {
            "Decompiled from $from. Read-only: every statement is on the line it had, but comments " +
                "and formatting are not kept."
        }
        return Function { editor -> EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).text(text) }
    }
}

/**
 * Opening a compiled script (`.rpyc`, `.rpymc`) the game has no source for opens its decompiled
 * copy instead.
 */
class RenpyCompiledEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean =
        file.fileType == RenpyCompiledFileType && RenpyDecompiledScripts.getInstance(project).decompiledForCompiled(file) != null

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        val copy = RenpyDecompiledScripts.getInstance(project).decompiledForCompiled(file)
        val target = copy?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
        val editor = CompiledScriptEditor(file, project, target)
        if (target != null) {
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                val manager = FileEditorManager.getInstance(project)
                manager.openFile(target, true)
                manager.closeFile(file)
            }, ModalityState.nonModal())
        }
        return editor
    }

    override fun getEditorTypeId(): String = "renpy-compiled"
    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class CompiledScriptEditor(private val file: VirtualFile, project: Project, target: VirtualFile?) :
    UserDataHolderBase(), FileEditor {
    private val panel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(16)
        val box = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }
        box.add(JLabel("${file.name} is a compiled Ren'Py script."))
        if (target != null) {
            box.add(ActionLink("Open the decompiled script") { FileEditorManager.getInstance(project).openFile(target, true) })
        }
        add(box, BorderLayout.NORTH)
    }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent? = null
    override fun getName(): String = "Compiled"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = file
    override fun dispose() {}
}

/**
 * Decompiles again when the game's compiled scripts or archives change, or a script's source
 * appears or goes away. Compiling a script that has its source (running or linting the game)
 * changes nothing here.
 */
class RenpyDecompiledFilesListener(private val project: Project) : BulkFileListener {
    private val support = FileUtil.toSystemIndependentName(PathManager.getSystemPath()) + "/renpy-support/"

    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        if (events.any { relevant(it) }) RenpyDecompiledScripts.getInstance(project).refresh()
    }

    private fun relevant(event: VFileEvent): Boolean {
        val path = event.path
        if (path.startsWith(support) || !path.contains("/game/")) return false
        val name = path.substringAfterLast('/')
        return when {
            name.endsWith(".rpa") -> true
            name.endsWith(".rpyc") || name.endsWith(".rpymc") -> {
                val stem = path.removeSuffix("c")
                val sources = if (name.endsWith(".rpyc")) listOf(stem, stem.removeSuffix(".rpy") + "_ren.py") else listOf(stem)
                sources.none { Files.exists(java.nio.file.Path.of(it)) }
            }
            name.endsWith(".rpy") || name.endsWith(".rpym") || name.endsWith("_ren.py") -> event !is VFileContentChangeEvent
            else -> false
        }
    }
}
